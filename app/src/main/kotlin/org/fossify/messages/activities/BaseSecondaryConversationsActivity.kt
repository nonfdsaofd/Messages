package org.fossify.messages.activities

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.extensions.areSystemAnimationsEnabled
import org.fossify.commons.extensions.beGoneIf
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.hideKeyboard
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.views.MyAppBarLayout
import org.fossify.commons.views.MyRecyclerView
import org.fossify.messages.adapters.BaseSecondaryConversationsAdapter
import org.fossify.messages.extensions.config
import org.fossify.messages.helpers.THREAD_ID
import org.fossify.messages.helpers.THREAD_TITLE
import org.fossify.messages.models.Conversation
import org.fossify.messages.models.Events
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode

abstract class BaseSecondaryConversationsActivity : SimpleActivity() {
    private var bus: EventBus? = null

    protected abstract val rootView: View
    protected abstract val conversationsListView: MyRecyclerView
    protected abstract val conversationsFastscrollerView: View
    protected abstract val placeholderView: TextView
    protected abstract val topAppBarView: MyAppBarLayout
    protected abstract val toolbarView: MaterialToolbar
    protected abstract val menuResId: Int
    protected abstract val emptyMenuItemId: Int
    protected abstract val emptyConfirmationMessageResId: Int
    protected abstract val emptyPlaceholderResId: Int

    protected abstract fun queryConversations(): List<Conversation>
    protected abstract fun clearAllConversations(onComplete: () -> Unit)
    protected abstract fun createAdapter(
        onRefresh: () -> Unit,
        itemClick: (Any) -> Unit
    ): BaseSecondaryConversationsAdapter

    protected open fun customizePlaceholder(textView: TextView) {}
    protected open fun customizeThreadIntent(intent: Intent) {}

    @SuppressLint("InlinedApi")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(rootView)
        setupOptionsMenu()

        setupEdgeToEdge(padBottomImeAndSystem = listOf(conversationsListView))
        setupMaterialScrollListener(
            scrollingView = conversationsListView,
            topAppBar = topAppBarView
        )

        loadConversations()
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(topAppBarView, NavigationIcon.Arrow)
        loadConversations()
    }

    override fun onDestroy() {
        super.onDestroy()
        bus?.let {
            if (it.isRegistered(this)) {
                it.unregister(this)
            }
        }
    }

    private fun setupOptionsMenu() {
        toolbarView.inflateMenu(menuResId)
        toolbarView.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                emptyMenuItemId -> removeAll()
                else -> return@setOnMenuItemClickListener false
            }
            return@setOnMenuItemClickListener true
        }
    }

    private fun updateOptionsMenu(conversations: ArrayList<Conversation>) {
        toolbarView.menu.apply {
            findItem(emptyMenuItemId).isVisible = conversations.isNotEmpty()
        }
    }

    protected fun loadConversations() {
        lifecycleScope.launch {
            val conversations = withContext(Dispatchers.IO) {
                ArrayList(queryConversations())
            }
            setupConversations(conversations)
        }

        val eventBus = EventBus.getDefault()
        bus = eventBus
        if (!eventBus.isRegistered(this)) {
            eventBus.register(this)
        }
    }

    private fun removeAll() {
        ConfirmationDialog(
            activity = this,
            message = "",
            messageId = emptyConfirmationMessageResId,
            positive = org.fossify.commons.R.string.yes,
            negative = org.fossify.commons.R.string.no
        ) {
            clearAllConversations {
                loadConversations()
            }
        }
    }

    private fun getOrCreateConversationsAdapter(): BaseSecondaryConversationsAdapter {
        var currAdapter = conversationsListView.adapter
        if (currAdapter == null) {
            hideKeyboard()
            currAdapter = createAdapter(
                onRefresh = { notifyDatasetChanged() },
                itemClick = { handleConversationClick(it) }
            )

            conversationsListView.adapter = currAdapter
            if (areSystemAnimationsEnabled) {
                conversationsListView.scheduleLayoutAnimation()
            }
        }
        return currAdapter as BaseSecondaryConversationsAdapter
    }

    private fun setupConversations(conversations: ArrayList<Conversation>) {
        val sortedConversations = conversations.sortedWith(
            compareByDescending<Conversation> { config.pinnedConversations.contains(it.threadId.toString()) }
                .thenByDescending { it.date }
        ).toMutableList() as ArrayList<Conversation>

        showOrHidePlaceholder(conversations.isEmpty())
        updateOptionsMenu(conversations)

        try {
            getOrCreateConversationsAdapter().updateConversations(sortedConversations)
        } catch (e: Exception) {
            Log.e(javaClass.simpleName, "Failed to update secondary conversations list", e)
            throw e
        }
    }

    private fun showOrHidePlaceholder(show: Boolean) {
        conversationsFastscrollerView.beGoneIf(show)
        placeholderView.beVisibleIf(show)
        customizePlaceholder(placeholderView)
        placeholderView.text = getString(emptyPlaceholderResId)
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun notifyDatasetChanged() {
        getOrCreateConversationsAdapter().notifyDataSetChanged()
    }

    private fun handleConversationClick(any: Any) {
        Intent(this, ThreadActivity::class.java).apply {
            val conversation = any as Conversation
            putExtra(THREAD_ID, conversation.threadId)
            putExtra(THREAD_TITLE, conversation.title)
            customizeThreadIntent(this)
            startActivity(this)
        }
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    fun refreshConversations(@Suppress("unused") event: Events.RefreshConversations) {
        loadConversations()
    }
}
