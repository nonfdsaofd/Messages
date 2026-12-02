package org.fossify.messages.helpers

import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmsIntentParserTest {

    @Test
    fun parse_smsToUriAndBody() {
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:13800138000;10086")).apply {
            putExtra("sms_body", "Hello test")
        }
        val parsed = SmsIntentParser.parse(intent)
        assertEquals("Hello test" to "13800138000;10086", parsed)
    }

    @Test
    fun parse_viewActionWithQueryBody() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("sms:10086?body=CXLL"))
        val parsed = SmsIntentParser.parse(intent)
        assertEquals("CXLL" to "10086", parsed)
    }

    @Test
    fun parse_unsupportedActionReturnsNull() {
        val intent = Intent(Intent.ACTION_MAIN)
        assertNull(SmsIntentParser.parse(intent))
    }
}
