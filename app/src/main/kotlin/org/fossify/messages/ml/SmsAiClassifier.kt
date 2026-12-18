package org.fossify.messages.ml

import android.annotation.SuppressLint
import android.content.Context
import android.util.LruCache
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

enum class SmsCategory(val id: Int) {
    NORMAL(0),
    SPAM(1),
    OTP(2)
}

data class SmsClassificationResult(
    val category: SmsCategory,
    val normalProb: Float,
    val spamProb: Float,
    val otpProb: Float,
    val otpCode: String?,
    val error: String? = null
)

class SmsAiClassifier private constructor(private val context: Context) {

    companion object {
        private const val MODEL_FILE = "sms_classifier.tflite"
        private const val VOCAB_FILE = "vocab.txt"
        private const val MAX_LEN = 180
        private const val MAX_VOCAB = 4500
        private const val HASH_BUCKETS = 500

        // This singleton is constructed with context.applicationContext, never an Activity.
        @field:SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: SmsAiClassifier? = null

        fun getInstance(context: Context): SmsAiClassifier {
            return instance ?: synchronized(this) {
                instance ?: SmsAiClassifier(context.applicationContext).also { instance = it }
            }
        }

        private val OTP_PATTERNS = listOf(
            Regex("""(?:验证码|校验码|动态码|确认码|安全码|随机密码|验证密码|短信密码|登录码|激活码)[：:\s是为]*([A-Za-z0-9]{4,8})"""),
            Regex("""([A-Za-z0-9]{4,8})[（(]\s*(?:登录|注册|身份|动态|安全)?验证码"""),
            Regex("""(?:verification\s+code|auth(?:entication)?\s+code|one[- ]time\s+pass(?:code|word)|security\s+code|OTP|passcode)[^A-Za-z0-9]{1,12}([A-Za-z0-9]{4,8})""", RegexOption.IGNORE_CASE),
            Regex("""\bG-([0-9]{6})\b"""),
            Regex("""\b([0-9]{4,8})\s+is\s+your\s+(?:[A-Za-z0-9]+\s+)?(?:verification|authentication|security|login|OTP)""", RegexOption.IGNORE_CASE)
        )

        private val OTP_KEYWORDS = listOf(
            "验证码", "校验码", "动态码", "随机密码", "验证密码", "短信密码",
            "verification code", "authentication code", "one-time", "passcode", "otp"
        )
    }

    private val charToId = HashMap<Int, Int>(MAX_VOCAB)
    @Volatile
    private var interpreter: Interpreter? = null
    private val initLock = Any()
    private val inferLock = Any()
    private val probCache = LruCache<String, FloatArray>(512)

    fun warmup() {
        runCatching { ensureInitialized() }
    }

    fun invalidateCache(body: String) {
        probCache.remove(body)
        probCache.remove(body.trim())
    }

    fun clearCache() {
        probCache.evictAll()
    }

    private fun ensureInitialized() {
        if (interpreter != null) return
        synchronized(initLock) {
            if (interpreter != null) return
            loadVocab()
            val options = Interpreter.Options().apply {
                setNumThreads(2)
            }
            interpreter = Interpreter(loadModelFile(), options)
        }
    }

    private fun loadVocab() {
        context.assets.open(VOCAB_FILE).bufferedReader(Charsets.UTF_8).useLines { lines ->
            var idx = 1
            for (raw in lines) {
                val codePoint = when (raw) {
                    "\\n" -> '\n'.code
                    "\\r" -> '\r'.code
                    "\\t" -> '\t'.code
                    else -> if (raw.isNotEmpty()) raw.codePointAt(0) else continue
                }
                charToId[codePoint] = idx++
            }
        }
    }

    private fun loadModelFile(): MappedByteBuffer {
        return context.assets.openFd(MODEL_FILE).use { afd ->
            FileInputStream(afd.fileDescriptor).use { fis ->
                fis.channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    afd.startOffset,
                    afd.declaredLength
                )
            }
        }
    }

    internal fun encodeToIds(text: String): IntArray {
        if (charToId.isEmpty()) {
            synchronized(initLock) {
                if (charToId.isEmpty()) loadVocab()
            }
        }
        val ids = IntArray(MAX_LEN)
        var charOffset = 0
        var tokenIndex = 0
        while (charOffset < text.length && tokenIndex < MAX_LEN) {
            val codePoint = text.codePointAt(charOffset)
            ids[tokenIndex++] = charToId[codePoint]
                ?: (((codePoint and 0x7FFFFFFF) % HASH_BUCKETS) + MAX_VOCAB + 1)
            charOffset += Character.charCount(codePoint)
        }
        return ids
    }

    private fun encodeToBuffer(text: String): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(MAX_LEN * 4).order(ByteOrder.nativeOrder())
        encodeToIds(text).forEach(buf::putInt)
        buf.rewind()
        return buf
    }

    fun extractOtpCode(body: String): String? {
        for (pattern in OTP_PATTERNS) {
            val match = pattern.find(body)
            if (match != null && match.groupValues.size > 1) {
                val candidate = match.groupValues[1]
                if (candidate.any { it.isDigit() }) {
                    return candidate
                }
            }
        }
        if (OTP_KEYWORDS.any { body.contains(it, ignoreCase = true) }) {
            val fallback = Regex("""(?<![0-9A-Za-z])([0-9]{4,8})(?![0-9A-Za-z])""").find(body)
            if (fallback != null) {
                return fallback.groupValues[1]
            }
        }
        return null
    }

    internal fun classifyBaseProbs(body: String): FloatArray {
        if (body.isBlank()) return floatArrayOf(1f, 0f, 0f)
        val cached = probCache.get(body)
        if (cached != null) return cached.copyOf()
        val probs = FloatArray(3)
        runCatching {
            ensureInitialized()
            val inputBuf = encodeToBuffer(body)
            val outputArr = Array(1) { FloatArray(3) }
            synchronized(inferLock) {
                interpreter?.run(inputBuf, outputArr)
            }
            System.arraycopy(outputArr[0], 0, probs, 0, 3)
            probCache.put(body, probs.copyOf())
        }.onFailure {
            android.util.Log.e("SmsAiClassifier", "TFLite inference failed", it)
            probs[0] = 1f
        }
        return probs
    }

    fun classify(body: String): SmsClassificationResult {
        val override = SmsFeedbackManager.getInstance(context).getOverrideLabel(body)
        val otpCandidate = extractOtpCode(body)

        if (body.isBlank()) {
            return SmsClassificationResult(SmsCategory.NORMAL, 1f, 0f, 0f, null)
        }

        if (override != null) {
            val category = when (override) {
                1 -> SmsCategory.SPAM
                2 -> SmsCategory.OTP
                else -> SmsCategory.NORMAL
            }
            return SmsClassificationResult(
                category = category,
                normalProb = if (category == SmsCategory.NORMAL) 1f else 0f,
                spamProb = if (category == SmsCategory.SPAM) 1f else 0f,
                otpProb = if (category == SmsCategory.OTP) 1f else 0f,
                otpCode = if (category == SmsCategory.OTP) otpCandidate else null
            )
        }

        val cached = probCache.get(body)
        val baseProbs = FloatArray(3)
        var tfliteFailed = false
        var tfliteError: String? = null
        if (cached != null) {
            System.arraycopy(cached, 0, baseProbs, 0, 3)
        } else {
            runCatching {
                ensureInitialized()
                val inputBuf = encodeToBuffer(body)
                val outputArr = Array(1) { FloatArray(3) }
                synchronized(inferLock) {
                    interpreter?.run(inputBuf, outputArr)
                }
                System.arraycopy(outputArr[0], 0, baseProbs, 0, 3)
                probCache.put(body, baseProbs.copyOf())
            }.onFailure {
                android.util.Log.e("SmsAiClassifier", "TFLite inference failed", it)
                tfliteFailed = true
                tfliteError = "${it.javaClass.simpleName}: ${it.message}"
                baseProbs[0] = 1f
            }
        }

        val probs = if (!tfliteFailed) {
            LocalResidualClassifier.getInstance(context).applyIfTrained(body, baseProbs)
        } else {
            baseProbs
        }

        val maxIdx = probs.indices.maxByOrNull { probs[it] } ?: 0
        val category = when (maxIdx) {
            1 -> SmsCategory.SPAM
            2 -> SmsCategory.OTP
            else -> SmsCategory.NORMAL
        }

        val finalCategory = if (category != SmsCategory.OTP && otpCandidate != null && (probs[2] >= 0.35f || tfliteFailed)) {
            SmsCategory.OTP
        } else {
            category
        }

        return SmsClassificationResult(
            category = finalCategory,
            normalProb = probs[0],
            spamProb = probs[1],
            otpProb = probs[2],
            otpCode = if (finalCategory == SmsCategory.OTP) otpCandidate else null,
            error = tfliteError
        )
    }
}
