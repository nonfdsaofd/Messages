package org.fossify.messages.activities

import android.view.View
import android.widget.TextView
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.appbar.MaterialToolbar
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.views.MyRecyclerView
import org.fossify.messages.R
import org.fossify.messages.adapters.ArchivedConversationsAdapter
import org.fossify.messages.adapters.BaseSecondaryConversationsAdapter
import org.fossify.messages.databinding.ActivityArchivedConversationsBinding
import org.fossify.messages.extensions.conversationsDB
import org.fossify.messages.extensions.removeAllArchivedConversations
import org.fossify.messages.models.Conversation

class ArchivedConversationsActivity : BaseSecondaryConversationsActivity() {
    private val binding by viewBinding(ActivityArchivedConversationsBinding::inflate)

    override val rootView: View get() = binding.root
    override val conversationsListView: MyRecyclerView get() = binding.conversationsList
    override val conversationsFastscrollerView: View get() = binding.conversationsFastscroller
    override val placeholderView: TextView get() = binding.noConversationsPlaceholder
    override val topAppBarView: AppBarLayout get() = binding.archiveAppbar
    override val toolbarView: MaterialToolbar get() = binding.archiveToolbar
    override val menuResId: Int = R.menu.archive_menu
    override val emptyMenuItemId: Int = R.id.empty_archive
    override val emptyConfirmationMessageResId: Int = R.string.empty_archive_confirmation
    override val emptyPlaceholderResId: Int = R.string.no_archived_conversations

    override fun queryConversations(): List<Conversation> = conversationsDB.getAllArchived()

    override fun clearAllConversations(onComplete: () -> Unit) {
        removeAllArchivedConversations(onComplete)
    }

    override fun createAdapter(
        onRefresh: () -> Unit,
        itemClick: (Any) -> Unit
    ): BaseSecondaryConversationsAdapter = ArchivedConversationsAdapter(
        activity = this,
        recyclerView = binding.conversationsList,
        onRefresh = onRefresh,
        itemClick = itemClick
    )

    override fun customizePlaceholder(textView: TextView) {
        textView.setTextColor(getProperTextColor())
    }
}
