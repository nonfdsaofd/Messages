package org.fossify.messages.helpers

import org.fossify.commons.helpers.ExportResult
import org.fossify.messages.models.Attachment
import org.fossify.messages.models.MessageAttachment
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

class BlockedKeywordsAndConvertersTest {

    @Test
    fun exportBlockedKeywords_writesLinesAndHandlesNullStream() {
        var nullResult: ExportResult? = null
        BlockedKeywordsExporter.exportBlockedKeywords(arrayListOf("贷款"), null) {
            nullResult = it
        }
        assertEquals(ExportResult.EXPORT_FAIL, nullResult)

        val out = ByteArrayOutputStream()
        var okResult: ExportResult? = null
        BlockedKeywordsExporter.exportBlockedKeywords(arrayListOf("贷款", "退订回T"), out) {
            okResult = it
        }
        assertEquals(ExportResult.EXPORT_OK, okResult)
        val text = out.toString(Charsets.UTF_8.name())
        assertEquals(listOf("贷款", "退订回T"), text.split(BLOCKED_KEYWORDS_EXPORT_DELIMITER))
    }

    @Test
    fun roomConverters_roundTripAttachments() {
        val converters = Converters()
        val list = arrayListOf(
            Attachment(id = 1L, messageId = 2L, uriString = "content://mms/1", mimetype = "image/jpeg", width = 100, height = 200, filename = "a.jpg")
        )
        val json = converters.attachmentListToJson(list)
        val restored = converters.jsonToAttachmentList(json)
        assertEquals(1, restored?.size)
        assertEquals("a.jpg", restored?.first()?.filename)

        val msgAtt = MessageAttachment(id = 10L, text = "hi", attachments = list)
        val msgAttJson = converters.messageAttachmentToJson(msgAtt)!!
        val restoredMsgAtt = converters.jsonToMessageAttachment(msgAttJson)
        assertEquals("hi", restoredMsgAtt?.text)
        assertEquals(1, restoredMsgAtt?.attachments?.size)
    }
}
