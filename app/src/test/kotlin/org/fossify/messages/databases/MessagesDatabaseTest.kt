package org.fossify.messages.databases

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.fossify.messages.models.Conversation
import org.fossify.messages.models.Draft
import org.fossify.messages.models.Message
import org.fossify.messages.extensions.escapeSqlLikeWildcards
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MessagesDatabaseTest {

    private lateinit var db: MessagesDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MessagesDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun conversationsDao_archiveUnarchiveAndSearch() {
        val conv1 = Conversation(
            threadId = 100L,
            snippet = "【京东】验证码123456",
            date = 1700000000,
            read = false,
            title = "10690000",
            photoUri = "",
            isGroupConversation = false,
            phoneNumber = "10690000",
            isArchived = false
        )
        val conv2 = Conversation(
            threadId = 200L,
            snippet = "广告促销",
            date = 1700000100,
            read = true,
            title = "张三",
            photoUri = "",
            isGroupConversation = false,
            phoneNumber = "13800138000",
            isArchived = false
        )
        db.ConversationsDao().insertOrUpdate(conv1)
        db.ConversationsDao().insertOrUpdate(conv2)

        assertEquals(2, db.ConversationsDao().getNonArchived().size)
        assertEquals(0, db.ConversationsDao().getAllArchived().size)

        db.ConversationsDao().moveToArchive(200L)
        assertEquals(1, db.ConversationsDao().getNonArchived().size)
        assertEquals(1, db.ConversationsDao().getAllArchived().size)
        assertEquals(200L, db.ConversationsDao().getAllArchived().first().threadId)

        db.ConversationsDao().unarchive(200L)
        assertEquals(2, db.ConversationsDao().getNonArchived().size)
        assertEquals(0, db.ConversationsDao().getAllArchived().size)

        val searchHits = db.ConversationsDao().getConversationsWithText("%张三%")
        assertEquals(1, searchHits.size)
        assertEquals(200L, searchHits.first().threadId)
    }

    @Test
    fun messagesDao_insertQueryAndDeleteThread() {
        val msg = Message(
            id = 1L,
            body = "【京东】验证码654321",
            type = 1,
            status = 0,
            participants = arrayListOf(),
            date = 1700000000,
            read = true,
            threadId = 100L,
            isMMS = false,
            attachment = null,
            senderPhoneNumber = "10690000",
            senderName = "京东",
            senderPhotoUri = "",
            subscriptionId = 1
        )
        db.MessagesDao().insertOrUpdate(msg)

        val found = db.MessagesDao().getMessagesWithText("%验证码%")
        assertEquals(1, found.size)
        assertEquals("【京东】验证码654321", found.first().body)

        db.MessagesDao().deleteThreadMessages(100L)
        assertTrue(db.MessagesDao().getMessagesWithText("%验证码%").isEmpty())
    }

    @Test
    fun draftsDao_insertFetchAndDelete() {
        val draft = Draft(threadId = 55L, body = "草稿内容", date = 1700000000L)
        db.DraftsDao().insertOrUpdate(draft)
        val loaded = db.DraftsDao().getDraftById(55L)
        assertNotNull(loaded)
        assertEquals("草稿内容", loaded?.body)

        db.DraftsDao().delete(55L)
        assertNull(db.DraftsDao().getDraftById(55L))
    }
    @Test
    fun daoSearch_treatsLikeWildcardsAsLiteralCharacters() {
        val literalTitle = Conversation(
            threadId = 301L, snippet = "", date = 1, read = true,
            title = "A_1", photoUri = "", isGroupConversation = false,
            phoneNumber = "", isArchived = false
        )
        val wildcardTitle = literalTitle.copy(threadId = 302L, title = "AX1")
        db.ConversationsDao().insertOrUpdate(literalTitle)
        db.ConversationsDao().insertOrUpdate(wildcardTitle)
        val conversationQuery = "%${"A_1".escapeSqlLikeWildcards()}%"
        val conversationIds = db.ConversationsDao().getConversationsWithText(conversationQuery).map { it.threadId }
        assertEquals(listOf(301L), conversationIds)

        val baseMessage = Message(
            id = 301L, body = "A_1", type = 1, status = 0,
            participants = arrayListOf(), date = 1, read = true, threadId = 301L,
            isMMS = false, attachment = null, senderPhoneNumber = "10086",
            senderName = "10086", senderPhotoUri = "", subscriptionId = 1
        )
        db.MessagesDao().insertOrUpdate(baseMessage)
        db.MessagesDao().insertOrUpdate(baseMessage.copy(id = 302L, body = "AX1"))
        val messageQuery = "%${"A_1".escapeSqlLikeWildcards()}%"
        assertEquals(listOf(301L), db.MessagesDao().getMessagesWithText(messageQuery).map { it.id })

        db.MessagesDao().insertOrUpdate(baseMessage.copy(id = 303L, body = "100%off"))
        db.MessagesDao().insertOrUpdate(baseMessage.copy(id = 304L, body = "100off"))
        val pctQuery = "%${"100%".escapeSqlLikeWildcards()}%"
        assertEquals(listOf(303L), db.MessagesDao().getMessagesWithText(pctQuery).map { it.id })

        db.MessagesDao().insertOrUpdate(baseMessage.copy(id = 305L, body = "path\\file"))
        db.MessagesDao().insertOrUpdate(baseMessage.copy(id = 306L, body = "pathfile"))
        val slashQuery = "%${"path\\".escapeSqlLikeWildcards()}%"
        assertEquals(listOf(305L), db.MessagesDao().getMessagesWithText(slashQuery).map { it.id })
    }

}
