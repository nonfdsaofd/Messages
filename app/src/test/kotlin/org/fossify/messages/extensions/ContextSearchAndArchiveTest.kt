package org.fossify.messages.extensions

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.Telephony.Mms
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ContextSearchAndArchiveTest {

    @Test
    fun shouldUnarchive_respectsKeepConversationsArchived() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.config.keepConversationsArchived = false
        assertTrue(context.shouldUnarchive())

        context.config.keepConversationsArchived = true
        assertFalse(context.shouldUnarchive())
    }

    @Test
    fun searchSystemSmsPage_emptyProviderDoesNotCrash() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val (rows, hasMore) = context.searchSystemSmsPage("验证码", limit = 50)
        assertTrue(rows.isEmpty())
        assertFalse(hasMore)
    }

    @Test
    fun fixUtf8Mojibake_repairsMmsLatin1SnippetAndDetectsMojibake() {
        val original = "【壁克峰】10月17日-23日，PEAK PERFORMANCE HELIUM 限时空间"
        val mojibake = String(original.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
        assertTrue(mojibake.looksLikeMojibake())
        assertFalse(original.looksLikeMojibake())
        assertFalse("Hello 123".looksLikeMojibake())
        assertEquals(original, mojibake.fixUtf8Mojibake())
        assertEquals(original, original.fixUtf8Mojibake())

        val truncatedMojibake = mojibake.dropLast(1)
        assertTrue(truncatedMojibake.looksLikeMojibake())
        assertTrue(truncatedMojibake.fixUtf8Mojibake().startsWith("【壁克峰】"))
    }

    @Test
    fun getMmsAttachment_concatenatesMultiplePlainTextPartsWithImage() {
        val fakeProvider = object : ContentProvider() {
            override fun onCreate() = true
            override fun query(
                uri: Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?
            ): Cursor {
                val cursor = MatrixCursor(arrayOf(Mms._ID, Mms.Part.CONTENT_TYPE, Mms.Part.TEXT))
                cursor.addRow(arrayOf<Any?>(101L, "image/jpeg", null))
                cursor.addRow(arrayOf<Any?>(102L, "text/plain", "【Dior迪奥】温暖节日季"))
                cursor.addRow(arrayOf<Any?>(103L, "text/plain", "拒收请回复R"))
                return cursor
            }

            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
        }
        ShadowContentResolver.registerProviderInternal("mms", fakeProvider)

        val context = ApplicationProvider.getApplicationContext<Context>()
        val attachment = context.getMmsAttachment(999L)
        assertEquals(1, attachment.attachments.size)
        assertEquals("image/jpeg", attachment.attachments[0].mimetype)
        assertEquals("【Dior迪奥】温暖节日季\n拒收请回复R", attachment.text)
    }
}
