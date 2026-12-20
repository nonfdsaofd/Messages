package org.fossify.messages.adapters

import android.view.Menu
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.extensions.notificationManager
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.views.MyRecyclerView
import org.fossify.messages.R
import org.fossify.messages.activities.SimpleActivity
import org.fossify.messages.extensions.deleteConversation
import org.fossify.messages.helpers.refreshConversations
import org.fossify.messages.models.Conversation

abstract class BaseSecondaryConversationsAdapter(
    activity: SimpleActivity,
    recyclerView: MyRecyclerView,
    onRefresh: () -> Unit,
    itemClick: (Any) -> Unit
) : BaseConversationsAdapter(activity, recyclerView, onRefresh, itemClick) {

    override fun prepareActionMode(menu: Menu) {}

    protected fun askConfirmAction(confirmationMessageResId: Int, action: () -> Unit) {
        val itemsCnt = selectedKeys.size
        val items = resources.getQuantityString(R.plurals.delete_conversations, itemsCnt, itemsCnt)
        val question = String.format(resources.getString(confirmationMessageResId), items)

        ConfirmationDialog(activity, question) {
            ensureBackgroundThread {
                action()
            }
        }
    }

    protected fun askConfirmDelete() {
        askConfirmAction(org.fossify.commons.R.string.deletion_confirmation) {
            deleteSelectedConversations()
        }
    }

    protected fun selectedConversations(): List<Conversation> {
        return currentList.filter { selectedKeys.contains(it.hashCode()) }
    }

    protected fun applyToSelectedConversations(operation: (Conversation) -> Unit) {
        if (selectedKeys.isEmpty()) {
            return
        }

        val conversationsToProcess = selectedConversations()
        conversationsToProcess.forEach(operation)
        removeConversationsFromList(conversationsToProcess)
    }

    private fun deleteSelectedConversations() {
        applyToSelectedConversations { conversation ->
            activity.deleteConversation(conversation.threadId)
            activity.notificationManager.cancel(conversation.threadId.hashCode())
        }
    }

    private fun removeConversationsFromList(removedConversations: List<Conversation>) {
        val newList = currentList.toMutableList().apply { removeAll(removedConversations) }

        activity.runOnUiThread {
            if (newList.none { selectedKeys.contains(it.hashCode()) }) {
                refreshConversations()
                finishActMode()
            } else {
                submitList(newList)
                if (newList.isEmpty()) {
                    refreshConversations()
                }
            }
        }
    }
}
