package org.fossify.messages.activities

import android.content.Intent
import android.view.View
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.views.MyAppBarLayout
import org.fossify.commons.views.MyRecyclerView
import org.fossify.messages.R
import org.fossify.messages.adapters.BaseSecondaryConversationsAdapter
import org.fossify.messages.adapters.RecycleBinConversationsAdapter
import org.fossify.messages.databinding.ActivityRecycleBinConversationsBinding
import org.fossify.messages.extensions.conversationsDB
import org.fossify.messages.extensions.emptyMessagesRecycleBin
import org.fossify.messages.helpers.IS_RECYCLE_BIN
import org.fossify.messages.models.Conversation

class RecycleBinConversationsActivity : BaseSecondaryConversationsActivity() {
    private val binding by viewBinding(ActivityRecycleBinConversationsBinding::inflate)

    override val rootView: View get() = binding.root
    override val conversationsListView: MyRecyclerView get() = binding.conversationsList
    override val conversationsFastscrollerView: View get() = binding.conversationsFastscroller
    override val placeholderView: TextView get() = binding.noConversationsPlaceholder
    override val topAppBarView: MyAppBarLayout get() = binding.recycleBinAppbar
    override val toolbarView: MaterialToolbar get() = binding.recycleBinToolbar
    override val menuResId: Int = R.menu.recycle_bin_menu
    override val emptyMenuItemId: Int = R.id.empty_recycle_bin
    override val emptyConfirmationMessageResId: Int = R.string.empty_recycle_bin_messages_confirmation
    override val emptyPlaceholderResId: Int = R.string.no_conversations_found

    override fun queryConversations(): List<Conversation> = conversationsDB.getAllWithMessagesInRecycleBin()

    override fun clearAllConversations(onComplete: () -> Unit) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                emptyMessagesRecycleBin()
            }
            onComplete()
        }
    }

    override fun createAdapter(
        onRefresh: () -> Unit,
        itemClick: (Any) -> Unit
    ): BaseSecondaryConversationsAdapter = RecycleBinConversationsAdapter(
        activity = this,
        recyclerView = binding.conversationsList,
        onRefresh = onRefresh,
        itemClick = itemClick
    )

    override fun customizeThreadIntent(intent: Intent) {
        intent.putExtra(IS_RECYCLE_BIN, true)
    }
}
