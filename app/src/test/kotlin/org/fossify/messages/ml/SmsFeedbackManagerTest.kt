package org.fossify.messages.ml

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.OutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmsFeedbackManagerTest {

    private lateinit var context: Context
    private lateinit var manager: SmsFeedbackManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "sms_feedback_dataset.jsonl").delete()
        SmsFeedbackManager.getInstance(context).resetForTest()
        manager = SmsFeedbackManager.getInstance(context)
    }

    @Test
    fun labelToName_mapsAllCategories() {
        assertEquals("normal", SmsFeedbackManager.labelToName(0))
        assertEquals("spam", SmsFeedbackManager.labelToName(1))
        assertEquals("otp", SmsFeedbackManager.labelToName(2))
    }

    @Test
    fun recordAndDeduplicateFeedback_andExportJsonl() {
        assertTrue(manager.recordFeedback("10691234", "【推广】 点击领取优惠券", 1, "normal"))
        assertTrue(manager.recordFeedback("10691234", "【推广】  点击领取优惠券 ", 0, "spam"))

        assertEquals(0, manager.getOverrideLabel("【推广】 点击领取优惠券"))
        assertNull(manager.getOverrideLabel("不存在的短信内容"))

        val outFile = File(context.cacheDir, "exported_feedback.jsonl")
        outFile.delete()
        val count = manager.exportToUri(Uri.fromFile(outFile))
        assertTrue(count >= 1)

        val lines = outFile.readLines().filter { it.isNotBlank() }
        val matching = lines.map { JSONObject(it) }.filter { it.getString("text").contains("点击领取优惠券") }
        assertEquals(1, matching.size)
        assertEquals(0, matching.first().getInt("label"))
        assertEquals("normal", matching.first().getString("label_name"))
    }


    @Test
    fun feedbackNormalization_handlesCanonicallyEquivalentUnicode() {
        assertTrue(manager.recordFeedback("10086", "Cafe\u0301 通知", 1, "normal"))
        assertEquals(1, manager.getOverrideLabel("Café 通知"))
    }

    @Test
    fun recordFeedback_reloadsLastLabelAfterManagerRecreation() {
        assertTrue(manager.recordFeedback("10086", "持久化反馈样本", 1, "normal"))
        manager.resetForTest()
        manager = SmsFeedbackManager.getInstance(context)
        assertEquals(1, manager.getOverrideLabel("持久化反馈样本"))
    }

    @Test
    fun loadFeedback_skipsCorruptedJsonLinesWithoutBlockingSubsequentLines() {
        val file = File(context.filesDir, "sms_feedback_dataset.jsonl")
        file.writeText(
            """{"text":"第一条正常样本","label":0}
{corrupted json line
{"text":"第二条垃圾样本","label":1}
""",
            Charsets.UTF_8
        )
        manager.resetForTest()
        manager = SmsFeedbackManager.getInstance(context)
        assertEquals(0, manager.getOverrideLabel("第一条正常样本"))
        assertEquals(1, manager.getOverrideLabel("第二条垃圾样本"))
    }

    @Test
    fun exportToUri_returnsMinusOneWhenWriteFails() {
        manager.recordFeedback("10086", "导出失败测试", 0, "normal")
        val failingUri = Uri.parse("content://test.failing.provider/export.jsonl")
        Shadows.shadowOf(context.contentResolver).registerOutputStream(
            failingUri,
            object : OutputStream() {
                override fun write(b: Int) {
                    throw IOException("Simulated write failure")
                }
            }
        )
        assertEquals(-1, manager.exportToUri(failingUri))
    }

    @Test
    fun recordFeedbackBatch_persistsAllValidEntriesAndCountsInvalid() {
        val requests = listOf(
            SmsFeedbackManager.FeedbackRequest("10086", "第一条批量样本", 0, "spam"),
            SmsFeedbackManager.FeedbackRequest("106901", "第二条批量样本", 1, "normal"),
            SmsFeedbackManager.FeedbackRequest("10010", "   ", 1, "normal"),
            SmsFeedbackManager.FeedbackRequest("10010", "无效标签样本", 9, "normal"),
        )
        val (saved, failed) = manager.recordFeedbackBatch(requests)
        assertEquals(2, saved)
        assertEquals(2, failed)
        assertEquals(0, manager.getOverrideLabel("第一条批量样本"))
        assertEquals(1, manager.getOverrideLabel("第二条批量样本"))
        assertNull(manager.getOverrideLabel("无效标签样本"))
    }

    @Test(expected = IOException::class)
    fun ensureLoaded_rethrowsIOExceptionWhenFileIsUnreadable() {
        val feedbackDir = File(context.filesDir, "sms_feedback_dataset.jsonl")
        feedbackDir.deleteRecursively()
        assertTrue(feedbackDir.mkdirs())
        try {
            manager.resetForTest()
            val fresh = SmsFeedbackManager.getInstance(context)
            fresh.getOverrideLabel("任何内容")
        } finally {
            feedbackDir.deleteRecursively()
        }
    }
}
