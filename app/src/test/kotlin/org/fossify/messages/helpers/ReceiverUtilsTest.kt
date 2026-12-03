package org.fossify.messages.helpers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.fossify.messages.extensions.config
import org.fossify.messages.ml.SmsFeedbackManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReceiverUtilsTest {

    private lateinit var context: Context

    private val diorSpamBody = """【Dior迪奥】温暖节日季翩然而至，迪奥倾呈节日赠礼系列，将艺术灵感与奇思妙想融入设计，以全新视角演绎品牌经典元素，为缤纷佳节增添别样灵感。

诚邀您点击 m.dior.cn/01b-1Z21fXA7 ，预约迪奥精品店，尊享专属顾问服务。或前往迪奥官方线上精品店 m.dior.cn/01b-27d1xlIw ，感受欢欣时刻。

欢迎微信关注「迪奥风尚服务号」，了解更多新品与活动资讯。如需帮助，您可致电迪奥服务热线 400 628 1616 。

拒收请回复R""".trimIndent()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.config.enableAiSpamFilter = true
        SmsFeedbackManager.getInstance(context).recordFeedback("1069181335888", diorSpamBody, 1, "normal")
    }

    @Test
    fun shouldArchiveAsAiSpam_detectsSpamWhenEnabledAndNotSavedContact() {
        assertTrue(ReceiverUtils.shouldArchiveAsAiSpam(context, "1069181335888", diorSpamBody))
        assertTrue(ReceiverUtils.shouldArchiveAsAiSpam(context, "", diorSpamBody))
    }

    @Test
    fun shouldArchiveAsAiSpam_respectsDisabledSettingAndNonSpamBody() {
        context.config.enableAiSpamFilter = false
        assertFalse(ReceiverUtils.shouldArchiveAsAiSpam(context, "1069181335888", diorSpamBody))

        context.config.enableAiSpamFilter = true
        assertFalse(ReceiverUtils.shouldArchiveAsAiSpam(context, "1069181335888", "   "))
        assertFalse(ReceiverUtils.shouldArchiveAsAiSpam(context, "1069181335888", "晚上7点一起去吃火锅吗？"))
    }
}
