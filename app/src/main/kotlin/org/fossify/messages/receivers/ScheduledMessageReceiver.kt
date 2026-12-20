package org.fossify.messages.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import org.fossify.commons.extensions.showErrorToast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.extensions.conversationsDB
import org.fossify.messages.extensions.deleteScheduledMessage
import org.fossify.messages.extensions.getAddresses
import org.fossify.messages.extensions.messagesDB
import org.fossify.messages.helpers.SCHEDULED_MESSAGE_ID
import org.fossify.messages.helpers.THREAD_ID
import org.fossify.messages.helpers.refreshConversations
import org.fossify.messages.helpers.refreshMessages
import org.fossify.messages.messaging.sendMessageCompatOrThrow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.minutes

class ScheduledMessageReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakelock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "simple.messenger:scheduled.message.receiver"
        )
        wakelock.acquire(1.minutes.inWholeMilliseconds)

        val pendingResult = goAsync()
        ensureBackgroundThread {
            try {
                handleIntent(context, intent)
            } finally {
                try {
                    if (wakelock.isHeld) wakelock.release()
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to release wakelock in ScheduledMessageReceiver", e)
                }

                pendingResult.finish()
            }
        }
    }

    private fun handleIntent(context: Context, intent: Intent) {
        val threadId = intent.getLongExtra(THREAD_ID, 0L)
        val messageId = intent.getLongExtra(SCHEDULED_MESSAGE_ID, 0L)
        val message = try {
            context.messagesDB.getScheduledMessageWithId(threadId, messageId)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load scheduled message threadId=$threadId messageId=$messageId", e)
            throw e
        }

        val addresses = message.participants.getAddresses()
        val attachments = message.attachment?.attachments ?: emptyList()

        try {
            val latch = CountDownLatch(1)
            val dispatchState = AtomicInteger(STATE_PENDING)
            val dispatchError = AtomicReference<Throwable?>(null)
            val posted = Handler(Looper.getMainLooper()).post {
                // Skip execution if the receiver already timed out before this runnable started.
                if (!dispatchState.compareAndSet(STATE_PENDING, STATE_RUNNING)) {
                    return@post
                }
                try {
                    context.sendMessageCompatOrThrow(message.body, addresses, message.subscriptionId, attachments)
                } catch (t: Throwable) {
                    dispatchError.set(t)
                } finally {
                    latch.countDown()
                }
            }
            if (!posted) {
                throw IllegalStateException("Failed to post scheduled message send dispatch messageId=$messageId")
            }

            if (!latch.await(30, TimeUnit.SECONDS)) {
                if (dispatchState.compareAndSet(STATE_PENDING, STATE_TIMED_OUT)) {
                    throw IllegalStateException("Timed out before scheduled message dispatch started messageId=$messageId")
                }
                if (!latch.await(15, TimeUnit.SECONDS)) {
                    throw IllegalStateException("Timed out while scheduled message dispatch was running messageId=$messageId")
                }
            }
            dispatchError.get()?.let { throw it }

            // delete temporary conversation and message only after send dispatch completed without error
            context.deleteScheduledMessage(messageId)
            context.conversationsDB.deleteThreadId(messageId)
            refreshMessages()
            refreshConversations()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to dispatch scheduled message messageId=$messageId", e)
            context.showErrorToast(e)
            throw e
        }
    }

    companion object {
        private const val TAG = "ScheduledMsgReceiver"
        private const val STATE_PENDING = 0
        private const val STATE_RUNNING = 1
        private const val STATE_TIMED_OUT = 2
    }
}
