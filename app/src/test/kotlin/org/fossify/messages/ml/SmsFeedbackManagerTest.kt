package org.fossify.messages.ml

import android.content.Context
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import org.robolectric.Robolectric
import java.io.FileNotFoundException
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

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
        manager.recordFeedback("10691234", "【推广】 点击领取优惠券", 1, "normal")
        manager.recordFeedback("10691234", "【推广】  点击领取优惠券 ", 0, "spam")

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

    class FailingExportProvider : ContentProvider() {
        override fun onCreate() = true
        override fun query(u: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? = null
        override fun getType(u: Uri): String? = null
        override fun insert(u: Uri, v: ContentValues?): Uri? = null
        override fun delete(u: Uri, s: String?, sa: Array<out String>?): Int = 0
        override fun update(u: Uri, v: ContentValues?, s: String?, sa: Array<out String>?): Int = 0
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            throw FileNotFoundException("Simulated export failure")
        }
    }

    @Test
    fun exportToUri_returnsMinusOneWhenStreamUnavailable() {
        Robolectric.setupContentProvider(FailingExportProvider::class.java, "test.failing.provider")
        manager.recordFeedback("10086", "导出失败测试", 0, "normal")
        val failingUri = Uri.parse("content://test.failing.provider/export.jsonl")
        assertEquals(-1, manager.exportToUri(failingUri))
    }
}
