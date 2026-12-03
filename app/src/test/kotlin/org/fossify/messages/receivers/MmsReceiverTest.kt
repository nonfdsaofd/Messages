package org.fossify.messages.receivers

import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.fossify.commons.models.PhoneNumber
import org.fossify.commons.models.SimpleContact
import org.fossify.messages.extensions.config
import org.fossify.messages.extensions.conversationsDB
import org.fossify.messages.ml.SmsFeedbackManager
import org.fossify.messages.models.Attachment
import org.fossify.messages.models.Conversation
import org.fossify.messages.models.Message
import org.fossify.messages.models.MessageAttachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.util.concurrent.Executors
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MmsReceiverTest {

    private lateinit var context: Context
    private lateinit var notificationManager: NotificationManager

    private val diorSpamBody = """【Dior迪奥】温暖节日季翩然而至，迪奥倾呈节日赠礼系列，将艺术灵感与奇思妙想融入设计，以全新视角演绎品牌经典元素，为缤纷佳节增添别样灵感。

诚邀您点击 m.dior.cn/01b-1Z21fXA7 ，预约迪奥精品店，尊享专属顾问服务。或前往迪奥官方线上精品店 m.dior.cn/01b-27d1xlIw ，感受欢欣时刻。

欢迎微信关注「迪奥风尚服务号」，了解更多新品与活动资讯。如需帮助，您可致电迪奥服务热线 400 628 1616 。

拒收请回复R""".trimIndent()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancelAll()
        context.config.enableAiSpamFilter = true
        context.config.isSystemArchiveSupported = false
        context.config.keepConversationsArchived = false
        SmsFeedbackManager.getInstance(context).recordFeedback("1069181335888", diorSpamBody, 1, "normal")
    }

    private fun buildMms(id: Long, threadId: Long, address: String, body: String): Message {
        val sender = SimpleContact(
            rawId = 0,
            contactId = 0,
            name = address,
            photoUri = "",
            phoneNumbers = arrayListOf(PhoneNumber(address, 0, "", address)),
            birthdays = ArrayList(),
            anniversaries = ArrayList()
        )
        val imageAttachment = Attachment(
            id = 10L,
            messageId = id,
            uriString = "content://mms/part/10",
            mimetype = "image/jpeg",
            width = 0,
            height = 0,
            filename = ""
        )
        return Message(
            id = id,
            body = body,
            type = 1,
            status = 0,
            participants = arrayListOf(sender),
            date = 1700000000,
            read = false,
            threadId = threadId,
            isMMS = true,
            attachment = MessageAttachment(id, body, arrayListOf(imageAttachment)),
            senderPhoneNumber = address,
            senderName = address,
            senderPhotoUri = "",
            subscriptionId = -1
        )
    }

    private fun runOffMainThread(block: () -> Unit) {
        val executor = Executors.newSingleThreadExecutor()
        try {
            executor.submit(block).get()
        } finally {
            executor.shutdown()
        }
    }

    @Test
    fun handleMmsMessage_archivesMarksReadAndSuppressesNotificationForAiSpam() = runOffMainThread {
        val threadId = 42L
        context.conversationsDB.insertOrUpdate(
            Conversation(
                threadId = threadId,
                snippet = diorSpamBody,
                date = 1700000000,
                read = false,
                title = "1069181335888",
                photoUri = "",
                isGroupConversation = false,
                phoneNumber = "1069181335888",
                isArchived = false
            )
        )

        val spamMms = buildMms(id = 1001L, threadId = threadId, address = "1069181335888", body = diorSpamBody)
        MmsReceiver().handleMmsMessage(context, spamMms, 128, "1069181335888")

        val updated = context.conversationsDB.getConversationWithThreadId(threadId)
        assertTrue("Spam MMS conversation should be archived", updated?.isArchived == true)
        assertTrue("Spam MMS conversation should be marked read", updated?.read == true)
        assertTrue(
            "Spam MMS should not post notification",
            Shadows.shadowOf(notificationManager).allNotifications.isEmpty()
        )
    }

    @Test
    fun handleMmsMessage_unarchivesAndNotifiesForNormalMms() {
        val threadId = 43L
        val normalBody = "晚上7点一起去吃火锅吗？"
        runOffMainThread {
            context.conversationsDB.insertOrUpdate(
                Conversation(
                    threadId = threadId,
                    snippet = normalBody,
                    date = 1700000001,
                    read = false,
                    title = "10086",
                    photoUri = "",
                    isGroupConversation = false,
                    phoneNumber = "10086",
                    isArchived = true
                )
            )

            val normalMms = buildMms(id = 1002L, threadId = threadId, address = "10086", body = normalBody)
            MmsReceiver().handleMmsMessage(context, normalMms, 128, "10086")

            val updated = context.conversationsDB.getConversationWithThreadId(threadId)
            assertEquals(false, updated?.isArchived)
        }

        val deadline = System.currentTimeMillis() + 3000L
        while (Shadows.shadowOf(notificationManager).allNotifications.isEmpty() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(50)
        }
        assertTrue(
            "Normal MMS should post notification",
            Shadows.shadowOf(notificationManager).allNotifications.isNotEmpty()
        )
    }

    @Test
    fun isContentBlocked_checksBlockedKeywords() {
        context.config.addBlockedKeyword("迪奥")
        val receiver = MmsReceiver()
        assertTrue(receiver.isContentBlocked(context, diorSpamBody))
        assertFalse(receiver.isContentBlocked(context, "晚上7点一起去吃火锅吗？"))
    }
}
