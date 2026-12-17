package org.fossify.messages.ml

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
class SmsAiClassifierTest {

    private lateinit var context: Context
    private lateinit var classifier: SmsAiClassifier

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        classifier = SmsAiClassifier.getInstance(context)
    }

    @Test
    fun extractOtpCode_chineseFormats() {
        assertEquals(
            "111111",
            classifier.extractOtpCode("【京东】验证码111111（仅用于短信登录，5分钟内有效，第2次），工作人员不会向您索要，请勿向任何人泄露，谨防被骗。")
        )
        assertEquals(
            "482910",
            classifier.extractOtpCode("【支付宝】验证码：482910，您正在登录支付宝，5分钟内有效，请勿泄露。")
        )
        assertEquals(
            "654321",
            classifier.extractOtpCode("【招商银行】动态码 654321，用于快捷支付。")
        )
        assertEquals(
            "908172",
            classifier.extractOtpCode("【微信】908172（登录验证码，请勿转发或告知他人）。")
        )
        assertEquals(
            "123456",
            classifier.extractOtpCode("【中国移动客户端】验证密码：123456。尊敬的客户，您好！")
        )
    }

    @Test
    fun extractOtpCode_englishFormats() {
        assertEquals("839201", classifier.extractOtpCode("Your Google verification code is 839201."))
        assertEquals("654321", classifier.extractOtpCode("G-654321 is your Google verification code."))
        assertEquals("482910", classifier.extractOtpCode("[GitHub] 482910 is your authentication code."))
        assertEquals("773311", classifier.extractOtpCode("Your one-time passcode for PayPal is 773311."))
    }

    @Test
    fun extractOtpCode_ignoresNonOtpNumbers() {
        assertNull(classifier.extractOtpCode("【顺丰速运】您的快件SF123456已到达驿站，请凭取件码 8291 领取。"))
        assertNull(classifier.extractOtpCode("【招商银行】您尾号8829卡支出128.00元，余额10240.00元。"))
        assertNull(classifier.extractOtpCode("晚上7点一起去吃火锅吗？"))
    }

    @Test
    fun modelAndVocabAssets_existAndNonEmpty() {
        val vocabLines = context.assets.open("vocab.txt").bufferedReader().readLines()
        assertTrue("vocab.txt should have entries", vocabLines.size > 1000)

        val modelSize = context.assets.open("sms_classifier.tflite").use { it.readBytes().size }
        assertTrue("sms_classifier.tflite should be non-empty", modelSize > 100_000)
    }

    @Test
    fun classify_blankReturnsNormal() {
        val res = classifier.classify("   ")
        assertEquals(SmsCategory.NORMAL, res.category)
        assertNull(res.otpCode)
    }

    @Test
    fun classify_respectsUserFeedbackOverride() {
        val body = "测试覆盖样本：您有10万元额度待领取"
        SmsFeedbackManager.getInstance(context).recordFeedback("10690000", body, 1, "normal")
        val res = classifier.classify(body)
        assertEquals(SmsCategory.SPAM, res.category)
        assertEquals(1f, res.spamProb, 0.001f)
        assertNull(res.otpCode)

        val otpBody = "【测试】验证码889900"
        SmsFeedbackManager.getInstance(context).recordFeedback("10690001", otpBody, 2, "normal")
        val otpRes = classifier.classify(otpBody)
        assertEquals(SmsCategory.OTP, otpRes.category)
        assertNotNull(otpRes.otpCode)
        assertEquals("889900", otpRes.otpCode)
    }
    @Test
    fun encodeToIds_treatsSupplementaryUnicodeAsOneToken() {
        val vocabLines = context.assets.open("vocab.txt").bufferedReader().readLines()
        val emojiIndex = vocabLines.indexOf("😀")
        assertTrue("Test emoji must exist in vocabulary", emojiIndex >= 0)
        val encoded = classifier.encodeToIds("😀A")
        assertEquals(emojiIndex + 1, encoded[0])
        assertTrue("The following character should be token two", encoded[1] != 0)
        assertEquals(0, encoded[2])
    }

}
