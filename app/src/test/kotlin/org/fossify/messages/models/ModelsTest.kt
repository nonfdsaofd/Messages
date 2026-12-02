package org.fossify.messages.models

import android.provider.Telephony.Sms
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsTest {

    @Test
    fun message_receivedVsSent() {
        val base = Message(
            id = 99L,
            body = "hi",
            type = Sms.MESSAGE_TYPE_INBOX,
            status = 0,
            participants = arrayListOf(),
            date = 1700000000,
            read = true,
            threadId = 1L,
            isMMS = false,
            attachment = null,
            senderPhoneNumber = "10086",
            senderName = "10086",
            senderPhotoUri = "",
            subscriptionId = 1
        )
        assertTrue(base.isReceivedMessage())
        val sent = base.copy(type = Sms.MESSAGE_TYPE_SENT)
        assertFalse(sent.isReceivedMessage())
    }

    @Test
    fun conversation_areContentsTheSame() {
        val c1 = Conversation(
            threadId = 1L,
            snippet = "hello",
            date = 100,
            read = true,
            title = "Alice",
            photoUri = "",
            isGroupConversation = false,
            phoneNumber = "123",
            isArchived = false
        )
        val c2 = c1.copy()
        val c3 = c1.copy(snippet = "changed")
        assertTrue(Conversation.areContentsTheSame(c1, c2))
        assertFalse(Conversation.areContentsTheSame(c1, c3))
    }
}
