package org.fossify.messages.receivers

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import org.fossify.commons.extensions.notificationManager
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.R
import org.fossify.messages.extensions.markThreadMessagesRead
import org.fossify.messages.helpers.OTP_CODE
import org.fossify.messages.helpers.THREAD_ID
import org.fossify.messages.helpers.refreshConversations

class CopyOtpReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val otpCode = intent.getStringExtra(OTP_CODE).orEmpty()
        if (otpCode.isBlank()) return

        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("OTP", otpCode))
        context.toast(context.getString(R.string.otp_copied, otpCode))

        val threadId = intent.getLongExtra(THREAD_ID, -1L)
        if (threadId != -1L) {
            context.notificationManager.cancel(threadId.hashCode())
            ensureBackgroundThread {
                context.markThreadMessagesRead(threadId)
                refreshConversations()
            }
        }
    }
}
