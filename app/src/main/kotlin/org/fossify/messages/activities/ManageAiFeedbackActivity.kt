package org.fossify.messages.activities

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.snackbar.Snackbar
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.dialogs.RadioGroupDialog
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fossify.commons.models.RadioItem
import org.fossify.messages.R
import org.fossify.messages.databinding.ActivityManageAiFeedbackBinding
import org.fossify.messages.databinding.ItemAiFeedbackBinding
import org.fossify.messages.extensions.config
import org.fossify.messages.helpers.refreshConversations
import org.fossify.messages.ml.LocalResidualClassifier
import org.fossify.messages.ml.LocalTrainingReport
import org.fossify.messages.ml.SmsAiClassifier
import org.fossify.messages.ml.SmsFeedbackEntry
import org.fossify.messages.ml.SmsFeedbackManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ManageAiFeedbackActivity : SimpleActivity() {

    private val binding by viewBinding(ActivityManageAiFeedbackBinding::inflate)
    private lateinit var feedbackManager: SmsFeedbackManager
    private lateinit var adapter: AiFeedbackAdapter
    private var allEntries: List<SmsFeedbackEntry> = emptyList()
    private var activeFilter: Int? = null // null = all, 0 = normal, 1 = spam, 2 = otp

    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri != null) {
                lifecycleScope.launch {
                    val count = withContext(Dispatchers.IO) { feedbackManager.exportToUri(uri) }
                    if (count >= 0) {
                        config.lastAiFeedbackExportTimestamp = System.currentTimeMillis()
                        toast(getString(R.string.ai_dataset_exported, count))
                    } else {
                        toast(R.string.ai_dataset_export_failed)
                    }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        feedbackManager = SmsFeedbackManager.getInstance(this)

        adapter = AiFeedbackAdapter(
            onItemClick = { entry -> showRelabelDialog(entry) },
            onDeleteClick = { entry -> deleteEntry(entry) }
        )
        binding.manageAiFeedbackList.adapter = adapter

        setupEdgeToEdge(padBottomImeAndSystem = listOf(binding.manageAiFeedbackList))
        setupMaterialScrollListener(
            scrollingView = binding.manageAiFeedbackList,
            topAppBar = binding.manageAiFeedbackAppbar
        )
        updateTextColors(binding.manageAiFeedbackWrapper)

        setupOptionsMenu()
        setupFilters()
        loadEntries()
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.manageAiFeedbackAppbar, NavigationIcon.Arrow)
        loadEntries()
    }

    private fun setupOptionsMenu() {
        binding.manageAiFeedbackToolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.export_ai_feedback -> {
                    if (allEntries.isEmpty()) {
                        toast(R.string.ai_dataset_empty)
                    } else {
                        exportLauncher.launch("sms_feedback_dataset.jsonl")
                    }
                    true
                }

                R.id.train_local_ai -> {
                    runLocalTraining()
                    true
                }

                R.id.reset_local_ai -> {
                    confirmResetLocalModel()
                    true
                }

                R.id.clear_all_ai_feedback -> {
                    if (allEntries.isNotEmpty()) {
                        ConfirmationDialog(
                            this,
                            getString(R.string.ai_feedback_clear_all_confirm),
                            positive = org.fossify.commons.R.string.yes,
                            negative = org.fossify.commons.R.string.no
                        ) {
                            lifecycleScope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    val cleared = feedbackManager.clearAll()
                                    if (cleared) {
                                        SmsAiClassifier.getInstance(this@ManageAiFeedbackActivity).clearCache()
                                    }
                                    cleared
                                }
                                if (ok) {
                                    toast(R.string.ai_feedback_cleared)
                                    refreshConversations()
                                    loadEntries()
                                } else {
                                    Log.e("ManageAiFeedbackActivity", "Failed to clear all AI feedback entries")
                                }
                            }
                        }
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun runLocalTraining() {
        if (allEntries.isEmpty()) {
            toast(R.string.local_ai_train_empty)
            return
        }
        val entriesSnapshot = allEntries.toList()
        val progress = AlertDialog.Builder(this)
            .setTitle(R.string.local_ai_train_title)
            .setMessage(R.string.local_ai_training_in_progress)
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            val (report, error) = try {
                val trained = withContext(Dispatchers.IO) {
                    val classifier = SmsAiClassifier.getInstance(this@ManageAiFeedbackActivity)
                    val residual = LocalResidualClassifier.getInstance(this@ManageAiFeedbackActivity)
                    val baseVal = residual.loadBaseValFromAssets()
                    residual.train(
                        entries = entriesSnapshot,
                        baseProbsProvider = { text -> classifier.classifyBaseProbs(text) },
                        baseValSamples = baseVal
                    )
                }
                trained to null
            } catch (e: Exception) {
                Log.e("ManageAiFeedbackActivity", "Local residual training failed", e)
                null to e
            }
            if (!isFinishing && !isDestroyed) {
                progress.dismiss()
                if (report != null) {
                    refreshConversations()
                    showTrainingReportDialog(report)
                } else if (error != null) {
                    toast(getString(R.string.local_ai_train_failed, error.message ?: error.javaClass.simpleName))
                }
            }
        }
    }

    private fun showTrainingReportDialog(report: LocalTrainingReport) {
        val total = report.sampleCount.coerceAtLeast(1)
        val beforePct = report.beforeCorrect * 100.0 / total
        val afterPct = report.afterCorrect * 100.0 / total
        val sizeKb = report.storageBytes / 1024.0

        val sb = StringBuilder()
        sb.appendLine(
            getString(
                R.string.local_ai_report_samples,
                report.sampleCount,
                report.normalCount,
                report.spamCount,
                report.otpCount
            )
        )
        sb.appendLine(
            getString(
                R.string.local_ai_report_alpha,
                String.format(Locale.US, "%.2f", report.selectedAlpha)
            )
        )
        sb.appendLine()
        sb.appendLine(
            getString(
                R.string.local_ai_report_accuracy,
                report.beforeCorrect,
                report.sampleCount,
                String.format(Locale.US, "%.1f", beforePct),
                report.afterCorrect,
                report.sampleCount,
                String.format(Locale.US, "%.1f", afterPct)
            )
        )
        if (report.spamTotal > 0) {
            sb.appendLine(
                getString(
                    R.string.local_ai_report_spam72,
                    report.beforeSpam72,
                    report.spamTotal,
                    report.afterSpam72,
                    report.spamTotal
                )
            )
        }
        sb.appendLine(
            getString(
                R.string.local_ai_report_loss,
                String.format(Locale.US, "%.4f", report.beforeLoss),
                String.format(Locale.US, "%.4f", report.afterLoss)
            )
        )
        sb.appendLine()
        sb.appendLine(
            getString(
                R.string.local_ai_report_per_class,
                report.beforeClassCorrect[0],
                report.afterClassCorrect[0],
                report.normalCount,
                report.beforeClassCorrect[1],
                report.afterClassCorrect[1],
                report.spamCount,
                report.beforeClassCorrect[2],
                report.afterClassCorrect[2],
                report.otpCount
            )
        )
        if (report.baseValCount > 0) {
            sb.appendLine()
            sb.appendLine(
                getString(
                    R.string.local_ai_report_base_val,
                    report.baseValCount,
                    String.format(Locale.US, "%.2f", report.baseValBeforeAcc * 100.0),
                    String.format(Locale.US, "%.2f", report.baseValAfterAcc * 100.0),
                    String.format(Locale.US, "%.4f", report.baseValBeforeMacroF1),
                    String.format(Locale.US, "%.4f", report.baseValAfterMacroF1),
                    report.baseValBeforeFp72,
                    report.baseValAfterFp72
                )
            )
        }
        sb.appendLine()
        sb.appendLine(
            getString(
                R.string.local_ai_report_model_stats,
                report.activeBuckets,
                String.format(Locale.US, "%.1f", sizeKb),
                report.durationMs
            )
        )
        sb.appendLine()
        sb.append(getString(R.string.local_ai_report_note))

        if (report.missedSamples.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine()
            sb.appendLine(getString(R.string.local_ai_report_missed_header))
            report.missedSamples.forEach { line ->
                sb.appendLine("• $line")
            }
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.local_ai_report_title)
            .setMessage(sb.toString())
            .setPositiveButton(org.fossify.commons.R.string.ok, null)
            .show()
    }

    private fun confirmResetLocalModel() {
        ConfirmationDialog(
            this,
            getString(R.string.local_ai_reset_confirm),
            positive = org.fossify.commons.R.string.yes,
            negative = org.fossify.commons.R.string.no
        ) {
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    LocalResidualClassifier.getInstance(this@ManageAiFeedbackActivity).clear()
                }
                if (ok) {
                    toast(R.string.local_ai_reset_done)
                    refreshConversations()
                } else {
                    Log.e("ManageAiFeedbackActivity", "Failed to reset local residual model")
                    toast(getString(R.string.local_ai_train_failed, "clear failed"))
                }
            }
        }
    }

    private fun setupFilters() {
        binding.filterAll.setOnClickListener { activeFilter = null; renderFiltered() }
        binding.filterSpam.setOnClickListener { activeFilter = 1; renderFiltered() }
        binding.filterNormal.setOnClickListener { activeFilter = 0; renderFiltered() }
        binding.filterOtp.setOnClickListener { activeFilter = 2; renderFiltered() }
        styleFilterChips()
    }

    private fun styleFilterChips() {
        val primary = getProperPrimaryColor()
        val textColor = getProperTextColor()
        val density = resources.displayMetrics.density

        val totalCount = allEntries.size
        val spamCount = allEntries.count { it.label == 1 }
        val normalCount = allEntries.count { it.label == 0 }
        val otpCount = allEntries.count { it.label == 2 }

        binding.filterAll.text = "${getString(R.string.ai_filter_all)} ($totalCount)"
        binding.filterSpam.text = "${getString(R.string.ai_filter_spam)} ($spamCount)"
        binding.filterNormal.text = "${getString(R.string.ai_filter_normal)} ($normalCount)"
        binding.filterOtp.text = "${getString(R.string.ai_filter_otp)} ($otpCount)"

        val chips: List<Pair<TextView, Int?>> = listOf(
            binding.filterAll to null,
            binding.filterSpam to 1,
            binding.filterNormal to 0,
            binding.filterOtp to 2
        )
        chips.forEach { (chip, filterValue) ->
            val selected = activeFilter == filterValue
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 18f * density
                if (selected) {
                    setColor(primary)
                } else {
                    setColor(Color.TRANSPARENT)
                    setStroke((1f * density).toInt(), (textColor and 0x00FFFFFF) or 0x44000000)
                }
            }
            chip.background = bg
            chip.setTextColor(if (selected) Color.WHITE else textColor)
        }
    }

    private fun loadEntries() {
        lifecycleScope.launch {
            allEntries = withContext(Dispatchers.IO) { feedbackManager.getAllEntries() }
            renderFiltered()
        }
    }

    private fun renderFiltered() {
        styleFilterChips()
        val filtered = if (activeFilter == null) {
            allEntries
        } else {
            allEntries.filter { it.label == activeFilter }
        }
        adapter.submit(filtered)
        binding.manageAiFeedbackPlaceholder.beVisibleIf(filtered.isEmpty())
    }

    private fun showRelabelDialog(entry: SmsFeedbackEntry) {
        val items = arrayListOf(
            RadioItem(0, getString(R.string.ai_filter_normal)),
            RadioItem(1, getString(R.string.ai_filter_spam)),
            RadioItem(2, getString(R.string.ai_filter_otp))
        )
        RadioGroupDialog(
            this,
            items,
            checkedItemId = entry.label,
            titleId = R.string.ai_feedback_relabel_title
        ) { newId ->
            val newLabel = newId as Int
            if (newLabel != entry.label) {
                lifecycleScope.launch {
                    val saved = withContext(Dispatchers.IO) {
                        val ok = feedbackManager.recordFeedback(entry.sender, entry.text, newLabel, entry.modelPred)
                        if (ok) {
                            SmsAiClassifier.getInstance(this@ManageAiFeedbackActivity).invalidateCache(entry.text)
                        }
                        ok
                    }
                    if (saved) {
                        toast(R.string.ai_feedback_relabel_done)
                        refreshConversations()
                        loadEntries()
                    } else {
                        Log.e("ManageAiFeedbackActivity", "Failed to save relabeled AI feedback entry")
                        toast(R.string.ai_feedback_save_failed)
                    }
                }
            }
        }
    }

    private fun deleteEntry(entry: SmsFeedbackEntry) {
        lifecycleScope.launch {
            val removed = withContext(Dispatchers.IO) {
                val entryRemoved = feedbackManager.removeFeedback(entry.text)
                if (entryRemoved != null) {
                    SmsAiClassifier.getInstance(this@ManageAiFeedbackActivity).invalidateCache(entry.text)
                }
                entryRemoved
            }
            if (removed != null) {
                refreshConversations()
                loadEntries()
                Snackbar.make(binding.root, R.string.ai_feedback_deleted, Snackbar.LENGTH_LONG)
                    .setAction(R.string.ai_feedback_undo) {
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                val restored = feedbackManager.restoreEntry(removed)
                                if (restored) {
                                    SmsAiClassifier.getInstance(this@ManageAiFeedbackActivity)
                                        .invalidateCache(removed.text)
                                } else {
                                    Log.e("ManageAiFeedbackActivity", "Failed to restore AI feedback entry")
                                }
                            }
                            refreshConversations()
                            loadEntries()
                        }
                    }
                    .show()
            } else {
                Log.w("ManageAiFeedbackActivity", "Failed to remove AI feedback entry")
            }
        }
    }

    private inner class AiFeedbackAdapter(
        private val onItemClick: (SmsFeedbackEntry) -> Unit,
        private val onDeleteClick: (SmsFeedbackEntry) -> Unit
    ) : RecyclerView.Adapter<AiFeedbackAdapter.VH>() {

        private var items: List<SmsFeedbackEntry> = emptyList()
        private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

        fun submit(newItems: List<SmsFeedbackEntry>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemAiFeedbackBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(items[position])
        }

        inner class VH(private val b: ItemAiFeedbackBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(entry: SmsFeedbackEntry) {
                val primary = getProperPrimaryColor()
                val textColor = getProperTextColor()
                val density = resources.displayMetrics.density

                val (labelText, badgeColor) = when (entry.label) {
                    1 -> getString(R.string.ai_filter_spam) to Color.parseColor("#D32F2F")
                    2 -> getString(R.string.ai_filter_otp) to primary
                    else -> getString(R.string.ai_filter_normal) to Color.parseColor("#2E7D32")
                }

                b.aiFeedbackItemLabel.text = labelText
                b.aiFeedbackItemLabel.setTextColor(Color.WHITE)
                b.aiFeedbackItemLabel.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10f * density
                    setColor(badgeColor)
                }

                val timeStr = if (entry.timestamp > 0L) dateFormat.format(Date(entry.timestamp)) else ""
                val metaParts = listOfNotNull(
                    entry.sender.takeIf { it.isNotBlank() },
                    timeStr.takeIf { it.isNotBlank() }
                )
                b.aiFeedbackItemMeta.text = metaParts.joinToString(" · ")
                b.aiFeedbackItemMeta.setTextColor(textColor)

                b.aiFeedbackItemBody.text = entry.text
                b.aiFeedbackItemBody.setTextColor(textColor)

                b.aiFeedbackItemDelete.applyColorFilter(textColor)
                b.aiFeedbackItemDelete.alpha = 0.7f
                b.aiFeedbackItemDelete.setOnClickListener { onDeleteClick(entry) }
                b.aiFeedbackItemHolder.setOnClickListener { onItemClick(entry) }
            }
        }
    }
}
