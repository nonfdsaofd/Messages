package org.fossify.messages.ml

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LocalResidualClassifierTest {

    private lateinit var context: Context
    private lateinit var classifier: LocalResidualClassifier

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        classifier = LocalResidualClassifier.getInstance(context)
        classifier.clear()
    }

    @After
    fun tearDown() {
        classifier.clear()
        classifier.resetForTest()
    }

    @Test
    fun stableHashIsDeterministicAndBounded() {
        val bytes = "限时优惠".toByteArray(Charsets.UTF_8)
        val h1 = LocalResidualClassifier.stableHash(bytes)
        val h2 = LocalResidualClassifier.stableHash(bytes)
        assertEquals(h1, h2)
        assertTrue(h1 in 0 until LocalResidualClassifier.N_BUCKETS)
    }

    @Test
    fun extractFeaturesIsL2Normalized() {
        val feats = LocalResidualClassifier.extractFeatures("  免费领取  vip 大礼包  ")
        assertTrue(feats.indices.isNotEmpty())
        var sumSq = 0.0
        for (v in feats.values) sumSq += (v * v).toDouble()
        assertEquals(1.0, sqrt(sumSq), 1e-4)
    }

    @Test
    fun trainWithSkewedSpamImprovesAccuracyWithoutNaNOrUnrelatedDrift() {
        val entries = listOf(
            SmsFeedbackEntry("s1", "限时特惠立即领取现金红包点击链接", 1, "106901", "normal", 1L),
            SmsFeedbackEntry("s2", "尊享VIP借贷额度十万免息速审链接", 1, "106902", "normal", 2L),
            SmsFeedbackEntry("s3", "积分即将清零点击兑换豪华奖品链接", 1, "106903", "normal", 3L),
            SmsFeedbackEntry("n1", "晚上七点一起在楼下吃饭吧", 0, "138000", "spam", 4L)
        )
        val baseProvider: (String) -> FloatArray = { text ->
            if (text.contains("吃饭")) floatArrayOf(0.25f, 0.70f, 0.05f)
            else floatArrayOf(0.80f, 0.15f, 0.05f)
        }

        val report = classifier.train(entries, baseProvider)
        assertEquals(4, report.sampleCount)
        assertEquals(1, report.normalCount)
        assertEquals(3, report.spamCount)
        assertEquals(0, report.otpCount)
        assertEquals(1.0f, report.selectedAlpha, 1e-6f)
        assertEquals(0, report.beforeCorrect)
        assertEquals(4, report.afterCorrect)
        assertEquals(0, report.beforeSpam72)
        assertEquals(3, report.afterSpam72)
        assertTrue(report.afterLoss < report.beforeLoss)
        assertTrue(report.activeBuckets > 0)
        assertTrue(report.storageBytes > 0L)

        // Verify persistence roundtrip on a fresh instance
        classifier.resetForTest()
        val reloaded = LocalResidualClassifier.getInstance(context)
        assertTrue(reloaded.hasModel())
        assertEquals(report.activeBuckets, reloaded.getActiveBucketCount())

        val spamPred = reloaded.applyIfTrained("限时特惠立即领取现金红包点击链接", floatArrayOf(0.80f, 0.15f, 0.05f))
        assertTrue(spamPred.all { it.isFinite() })
        assertTrue(spamPred[1] >= LocalResidualClassifier.SPAM_THRESHOLD)

        val normPred = reloaded.applyIfTrained("晚上七点一起在楼下吃饭吧", floatArrayOf(0.25f, 0.70f, 0.05f))
        assertTrue(normPred.all { it.isFinite() })
        assertEquals(0, LocalResidualClassifier.argmax(normPred))

        // Unrelated message with zero overlapping n-grams must stay unchanged (b = 0 frozen)
        val baseUnrelated = floatArrayOf(0.92f, 0.05f, 0.03f)
        val unrelatedPred = reloaded.applyIfTrained("xyzqwe", baseUnrelated)
        assertEquals(baseUnrelated[0], unrelatedPred[0], 1e-4f)
        assertEquals(baseUnrelated[1], unrelatedPred[1], 1e-4f)
        assertEquals(baseUnrelated[2], unrelatedPred[2], 1e-4f)

        // Clear rolls back to base model
        assertTrue(reloaded.clear())
        assertFalse(reloaded.hasModel())
        val afterClear = reloaded.applyIfTrained("限时特惠立即领取现金红包点击链接", floatArrayOf(0.80f, 0.15f, 0.05f))
        assertEquals(0.80f, afterClear[0], 1e-6f)
    }

    @Test
    fun autoAlphaThrottlesWhenBaseValidationRegresses() {
        // Feedback labels a normal-sounding pattern as spam; base val has 3 identical normal SMS near threshold.
        val entries = listOf(
            SmsFeedbackEntry("f1", "您本月话费账单已出请及时查收", 1, "10086", "normal", 1L),
            SmsFeedbackEntry("f2", "您本月话费账单已出请注意核对", 1, "10086", "normal", 2L)
        )
        val baseVal = listOf(
            BaseValSample("您本月话费账单已出请及时查收", 0),
            BaseValSample("您本月话费账单已出请注意核对", 0),
            BaseValSample("您本月话费账单已出详情见账单", 0),
            BaseValSample("明天早上八点开会别迟到", 0),
            BaseValSample("限时特惠点击链接领奖", 1),
            BaseValSample("您的验证码是123456", 2)
        )
        val baseProvider: (String) -> FloatArray = { text ->
            when {
                text.contains("验证码") -> floatArrayOf(0.02f, 0.02f, 0.96f)
                text.contains("点击链接") -> floatArrayOf(0.05f, 0.92f, 0.03f)
                text.contains("话费账单") -> floatArrayOf(0.55f, 0.42f, 0.03f)
                else -> floatArrayOf(0.92f, 0.05f, 0.03f)
            }
        }

        val report = classifier.train(entries, baseProvider, baseValSamples = baseVal)
        assertEquals(baseVal.size, report.baseValCount)
        assertTrue(report.selectedAlpha < 1.0f)
        assertTrue(report.baseValAfterFp72 - report.baseValBeforeFp72 <= LocalResidualClassifier.MAX_ALLOWED_FP_INCREASE)
    }

    @Test(expected = IOException::class)
    fun ensureLoaded_rethrowsIOExceptionWhenWeightsFileIsUnreadable() {
        classifier.resetForTest()
        val weightsDir = File(context.filesDir, LocalResidualClassifier.WEIGHTS_FILE)
        weightsDir.deleteRecursively()
        assertTrue(weightsDir.mkdirs())
        try {
            val fresh = LocalResidualClassifier.getInstance(context)
            fresh.applyIfTrained("test", floatArrayOf(0.8f, 0.1f, 0.1f))
        } finally {
            weightsDir.deleteRecursively()
        }
    }
}
