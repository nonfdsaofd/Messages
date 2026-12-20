package org.fossify.messages.services

import android.app.Service
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.klinker.android.send_message.Settings
import org.fossify.messages.messaging.sendMessageCompat

class HeadlessSmsSendService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (intent == null) {
                return START_NOT_STICKY
            }

            val number = Uri.decode(
                intent.dataString!!.removePrefix("sms:").removePrefix("smsto:").removePrefix("mms").removePrefix("mmsto:").trim()
            )
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!text.isNullOrEmpty()) {
                val addresses = listOf(number)
                val subId = Settings.DEFAULT_SUBSCRIPTION_ID
                sendMessageCompat(text, addresses, subId, emptyList())
            }
        } catch (e: Exception) {
            Log.e("HeadlessSmsSendService", "Failed to send headless SMS reply", e)
            throw e
        }

        return super.onStartCommand(intent, flags, startId)
    }
}
