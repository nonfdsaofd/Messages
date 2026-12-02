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
}
