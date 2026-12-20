package org.fossify.messages.receivers

import android.content.Context
import android.net.Uri
import android.util.Log
import com.bumptech.glide.Glide
import com.klinker.android.send_message.MmsReceivedReceiver
import org.fossify.commons.extensions.baseConfig
import org.fossify.commons.extensions.getMyContactsCursor
import org.fossify.commons.extensions.isNumberBlocked
import org.fossify.commons.extensions.showErrorToast
import org.fossify.commons.helpers.ContactLookupResult
import org.fossify.commons.helpers.SimpleContactsHelper
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.R
import org.fossify.messages.extensions.getConversations
import org.fossify.messages.extensions.getLatestMMS
import org.fossify.messages.extensions.getMMS
import org.fossify.messages.extensions.getNameFromAddress
import org.fossify.messages.extensions.insertOrUpdateConversation
import org.fossify.messages.extensions.markThreadMessagesRead
import org.fossify.messages.extensions.shouldUnarchive
import org.fossify.messages.extensions.showReceivedMessageNotification
import org.fossify.messages.extensions.updateConversationArchivedStatus
import org.fossify.messages.helpers.ReceiverUtils
import org.fossify.messages.helpers.ReceiverUtils.isMessageFilteredOut
import org.fossify.messages.helpers.refreshConversations
import org.fossify.messages.helpers.refreshMessages
import org.fossify.messages.models.Message

class MmsReceiver : MmsReceivedReceiver() {

    override fun isAddressBlocked(context: Context, address: String): Boolean {
        if (context.isNumberBlocked(address)) return true
        if (context.baseConfig.blockUnknownNumbers) {
            val privateCursor = context.getMyContactsCursor(favoritesOnly = false, withPhoneNumbersOnly = true)
            val result = SimpleContactsHelper(context).existsSync(address, privateCursor)
            return result == ContactLookupResult.NotFound
        }

        return false
    }

    override fun isContentBlocked(context: Context, content: String): Boolean {
        return isMessageFilteredOut(context, content)
    }

    override fun onMessageReceived(context: Context, messageUri: Uri?) {
        val appContext = context.applicationContext
        val mms = if (messageUri != null) {
            appContext.getMMS(messageUri)
        } else {
            appContext.getLatestMMS()
        } ?: return

        val address = mms.getSender()?.phoneNumbers?.firstOrNull()?.normalizedNumber ?: mms.senderPhoneNumber
        val size = appContext.resources.getDimension(R.dimen.notification_large_icon_size).toInt()
        ensureBackgroundThread {
            handleMmsMessage(appContext, mms, size, address)
        }
    }

    override fun onError(context: Context, error: String) {
        context.showErrorToast(context.getString(R.string.couldnt_download_mms))
    }

    internal fun handleMmsMessage(
        context: Context,
        mms: Message,
        size: Int,
        address: String
    ) {
        val isAiSpam = ReceiverUtils.shouldArchiveAsAiSpam(context, address, mms.body)

        val conversation = context.getConversations(mms.threadId).firstOrNull()
        if (conversation != null) {
            try {
                context.insertOrUpdateConversation(conversation)
            } catch (e: Exception) {
                Log.e("MmsReceiver", "Failed to sync conversation ${mms.threadId} after MMS receive", e)
                throw e
            }
        }

        if (isAiSpam) {
            context.updateConversationArchivedStatus(mms.threadId, true)
            context.markThreadMessagesRead(mms.threadId)
            refreshMessages()
            refreshConversations()
            return
        }

        val attachmentUri = mms.attachment?.attachments?.firstOrNull()?.getUri()
        val glideBitmap = if (attachmentUri != null) {
            try {
                Glide.with(context)
                    .asBitmap()
                    .load(attachmentUri)
                    .centerCrop()
                    .into(size, size)
                    .get()
            } catch (e: Exception) {
                Log.w("MmsReceiver", "Failed to load MMS attachment thumbnail: $attachmentUri", e)
                null
            }
        } else {
            null
        }

        val senderName = context.getMyContactsCursor(favoritesOnly = false, withPhoneNumbersOnly = true).use {
            context.getNameFromAddress(address, it)
        }

        context.showReceivedMessageNotification(
            messageId = mms.id,
            isMms = true,
            address = address,
            senderName = senderName,
            body = mms.body,
            threadId = mms.threadId,
            bitmap = glideBitmap
        )

        if (context.shouldUnarchive()) {
            context.updateConversationArchivedStatus(mms.threadId, false)
        }
        refreshMessages()
        refreshConversations()
    }
}
