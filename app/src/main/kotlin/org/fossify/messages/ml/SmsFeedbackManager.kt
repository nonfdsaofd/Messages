package org.fossify.messages.ml

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.Normalizer

data class SmsFeedbackEntry(
    val key: String,
    val text: String,
    val label: Int,
    val sender: String,
    val modelPred: String,
    val timestamp: Long
)

class SmsFeedbackManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "SmsFeedbackManager"
        private const val FEEDBACK_FILE = "sms_feedback_dataset.jsonl"

        // This singleton is constructed with context.applicationContext, never an Activity.
        @field:SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: SmsFeedbackManager? = null

        fun getInstance(context: Context): SmsFeedbackManager {
            return instance ?: synchronized(this) {
                instance ?: SmsFeedbackManager(context.applicationContext).also { instance = it }
            }
        }

        fun labelToName(label: Int): String = when (label) {
            1 -> "spam"
            2 -> "otp"
            else -> "normal"
        }

        internal fun normalize(text: String): String =
            Normalizer.normalize(text.trim().replace(Regex("\\s+"), " "), Normalizer.Form.NFC)
    }

    data class FeedbackRequest(
        val sender: String,
        val body: String,
        val label: Int,
        val modelPred: String
    )

    private val lock = Any()
    // Single source of truth for all feedback entries and label overrides.
    private val entriesMap = LinkedHashMap<String, SmsFeedbackEntry>()
    @Volatile
    private var loaded = false

    private fun feedbackFile(): File = File(context.filesDir, FEEDBACK_FILE)

    private fun parseLine(line: String): SmsFeedbackEntry? {
        if (line.isBlank()) return null
        return try {
            val obj = JSONObject(line)
            val rawText = obj.optString("text", "").trim()
            val key = normalize(rawText)
            val lbl = obj.optInt("label", -1)
            if (key.isEmpty() || lbl !in 0..2) {
                Log.w(TAG, "Skipping invalid SMS feedback entry (empty text or invalid label=$lbl)")
                return null
            }
            SmsFeedbackEntry(
                key = key,
                text = rawText,
                label = lbl,
                sender = obj.optString("sender", ""),
                modelPred = obj.optString("model_pred", ""),
                timestamp = obj.optLong("timestamp", 0L)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Skipping corrupted SMS feedback JSON line", e)
            null
        }
    }

    private fun entryToJson(entry: SmsFeedbackEntry): String = JSONObject().apply {
        put("text", entry.text)
        put("label", entry.label)
        put("label_name", labelToName(entry.label))
        put("sender", entry.sender)
        put("model_pred", entry.modelPred)
        put("timestamp", entry.timestamp)
    }.toString()

    private fun persistEntriesLocked(file: File, entries: Collection<SmsFeedbackEntry>) {
        val content = if (entries.isEmpty()) {
            ""
        } else {
            entries.joinToString("\n", postfix = "\n") { entryToJson(it) }
        }
        writeAtomically(file, content.toByteArray(Charsets.UTF_8))
    }

    /**
     * Applies [mutate] to a staged copy of [entriesMap], persists atomically,
     * and swaps in-memory state only after a durable write succeeds.
     */
    private fun <R> mutateAndPersist(mutate: (LinkedHashMap<String, SmsFeedbackEntry>) -> Pair<Boolean, R>): R {
        ensureLoaded()
        synchronized(lock) {
            val updated = LinkedHashMap(entriesMap)
            val (dirty, result) = mutate(updated)
            if (dirty) {
                persistEntriesLocked(feedbackFile(), updated.values)
                entriesMap.clear()
                entriesMap.putAll(updated)
            }
            return result
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val file = feedbackFile()
            val loadedEntries = LinkedHashMap<String, SmsFeedbackEntry>()
            if (file.exists() || File("${file.path}.bak").exists()) {
                try {
                    AtomicFile(file).openRead().bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            val parsed = parseLine(line) ?: return@forEach
                            loadedEntries.remove(parsed.key)
                            loadedEntries[parsed.key] = parsed
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Unable to load SMS feedback", e)
                    throw e
                }
            }
            entriesMap.clear()
            entriesMap.putAll(loadedEntries)
            loaded = true
        }
    }

    fun getOverrideLabel(body: String): Int? {
        ensureLoaded()
        synchronized(lock) {
            return entriesMap[normalize(body)]?.label
        }
    }

    fun getAllEntries(): List<SmsFeedbackEntry> {
        ensureLoaded()
        synchronized(lock) {
            return entriesMap.values.sortedByDescending { it.timestamp }
        }
    }

    fun getNewCountSince(timestamp: Long): Int {
        ensureLoaded()
        synchronized(lock) {
            if (timestamp <= 0L) return entriesMap.size
            return entriesMap.values.count { it.timestamp > timestamp }
        }
    }

    /**
     * Saves the latest human label for a normalized message body.
     * The classifier itself only consumes the message body, so its override key deliberately
     * matches the model input rather than the sender. The sender is retained as training metadata.
     * Returns false when persistence fails; in-memory state is changed only after a durable write.
     */
    fun recordFeedback(sender: String, body: String, label: Int, modelPred: String): Boolean {
        if (body.isBlank() || label !in 0..2) return false
        return try {
            val key = normalize(body)
            val newEntry = SmsFeedbackEntry(
                key = key,
                text = body.trim(),
                label = label,
                sender = sender,
                modelPred = modelPred,
                timestamp = System.currentTimeMillis()
            )
            mutateAndPersist { updated ->
                updated.remove(key)
                updated[key] = newEntry
                true to true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unable to persist SMS feedback", e)
            false
        }
    }

    /**
     * Persists a batch of human feedback labels in a single atomic rewrite and fsync.
     * Returns (savedCount, failedCount).
     */
    fun recordFeedbackBatch(requests: List<FeedbackRequest>): Pair<Int, Int> {
        if (requests.isEmpty()) return 0 to 0
        val now = System.currentTimeMillis()
        val validEntries = ArrayList<SmsFeedbackEntry>(requests.size)
        var invalidCount = 0
        requests.forEach { req ->
            if (req.body.isBlank() || req.label !in 0..2) {
                invalidCount++
                return@forEach
            }
            val key = normalize(req.body)
            validEntries.add(
                SmsFeedbackEntry(
                    key = key,
                    text = req.body.trim(),
                    label = req.label,
                    sender = req.sender,
                    modelPred = req.modelPred,
                    timestamp = now
                )
            )
        }
        if (validEntries.isEmpty()) return 0 to invalidCount
        return try {
            mutateAndPersist { updated ->
                validEntries.forEach { entry ->
                    updated.remove(entry.key)
                    updated[entry.key] = entry
                }
                true to (validEntries.size to invalidCount)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unable to batch persist SMS feedback", e)
            0 to requests.size
        }
    }

    fun removeFeedback(body: String): SmsFeedbackEntry? {
        if (body.isBlank()) return null
        val key = normalize(body)
        return try {
            mutateAndPersist { updated ->
                val existing = updated.remove(key) ?: return@mutateAndPersist false to null
                true to existing
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unable to remove SMS feedback", e)
            null
        }
    }

    fun removeFeedbackBatch(bodies: List<String>): Int {
        if (bodies.isEmpty()) return 0
        val keys = bodies.filter { it.isNotBlank() }.map { normalize(it) }.toSet()
        if (keys.isEmpty()) return 0
        return try {
            mutateAndPersist { updated ->
                val removedKeys = keys.filter { updated.containsKey(it) }
                if (removedKeys.isEmpty()) return@mutateAndPersist false to 0
                removedKeys.forEach { updated.remove(it) }
                true to removedKeys.size
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unable to batch remove SMS feedback", e)
            0
        }
    }

    fun restoreEntry(entry: SmsFeedbackEntry): Boolean {
        if (entry.text.isBlank() || entry.label !in 0..2) return false
        return try {
            val key = normalize(entry.text)
            val normalizedEntry = entry.copy(key = key)
            mutateAndPersist { updated ->
                updated.remove(key)
                updated[key] = normalizedEntry
                true to true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unable to restore SMS feedback", e)
            false
        }
    }

    fun clearAll(): Boolean {
        return try {
            mutateAndPersist { updated ->
                updated.clear()
                true to true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unable to clear SMS feedback", e)
            false
        }
    }

    private fun writeAtomically(file: File, content: ByteArray) {
        val atomicFile = AtomicFile(file)
        var stream: FileOutputStream? = null
        try {
            stream = atomicFile.startWrite()
            stream.write(content)
            stream.fd.sync()
            atomicFile.finishWrite(stream)
        } catch (error: Throwable) {
            stream?.let(atomicFile::failWrite)
            throw error
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            entriesMap.clear()
            loaded = false
        }
        synchronized(Companion) {
            instance = null
        }
    }

    fun getFeedbackCount(): Int {
        ensureLoaded()
        synchronized(lock) {
            return entriesMap.size
        }
    }

    fun exportToUri(uri: Uri): Int {
        ensureLoaded()
        synchronized(lock) {
            val file = feedbackFile()
            return try {
                val hasSavedFile = file.exists() || File("${file.path}.bak").exists()
                val content = if (hasSavedFile) AtomicFile(file).openRead().use { it.readBytes() } else byteArrayOf()
                val output = context.contentResolver.openOutputStream(uri)
                if (output == null) {
                    Log.e(TAG, "Unable to open output stream for SMS feedback export: $uri")
                    return -1
                }
                output.use { out -> out.write(content) }
                entriesMap.size
            } catch (e: Exception) {
                Log.e(TAG, "Unable to export SMS feedback to $uri", e)
                -1
            }
        }
    }
}
