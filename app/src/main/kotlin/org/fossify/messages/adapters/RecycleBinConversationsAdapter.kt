package org.fossify.messages.adapters

import org.fossify.commons.views.MyRecyclerView
import org.fossify.messages.R
import org.fossify.messages.activities.SimpleActivity
import org.fossify.messages.extensions.restoreAllMessagesFromRecycleBinForConversation

class RecycleBinConversationsAdapter(
    activity: SimpleActivity,
    recyclerView: MyRecyclerView,
    onRefresh: () -> Unit,
    itemClick: (Any) -> Unit
) : BaseSecondaryConversationsAdapter(activity, recyclerView, onRefresh, itemClick) {
    override fun getActionMenuId() = R.menu.cab_recycle_bin_conversations

    override fun actionItemPressed(id: Int) {
        if (selectedKeys.isEmpty()) {
            return
        }

        when (id) {
            R.id.cab_delete -> askConfirmDelete()
            R.id.cab_restore -> askConfirmAction(R.string.restore_confirmation) {
                applyToSelectedConversations { conversation ->
                    activity.restoreAllMessagesFromRecycleBinForConversation(conversation.threadId)
                }
            }
            R.id.cab_select_all -> selectAll()
        }
    }
}
