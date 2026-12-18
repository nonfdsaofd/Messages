package org.fossify.messages.ml

import android.annotation.SuppressLint
import android.content.Context
import android.util.AtomicFile
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

data class LocalTrainingReport(
    val sampleCount: Int,
    val normalCount: Int,
    val spamCount: Int,
    val otpCount: Int,
    val activeBuckets: Int,
    val storageBytes: Long,
    val durationMs: Long,
    val beforeCorrect: Int,
    val afterCorrect: Int,
    val beforeSpam72: Int,
    val afterSpam72: Int,
    val spamTotal: Int,
    val beforeLoss: Float,
    val afterLoss: Float,
    val beforeClassCorrect: IntArray,
    val afterClassCorrect: IntArray,
    val missedSamples: List<String>
)

internal class SparseFeatures(
    val indices: IntArray,
    val values: FloatArray
)

/**
 * Pure-Kotlin on-device residual classifier trained on user feedback samples.
 *
 * Feature representation: L2-normalized char 2-gram and 3-gram counts hashed into
 * [N_BUCKETS] buckets using FNV-1a (32-bit).
 * Model: single linear layer Dense(3, softmax) added in log-probability space on top
 * of the frozen TFLite TextCNN output, with bias fixed at b = 0 to prevent class-prior
 * drift when user feedback is heavily skewed toward spam.
 *
 * All training and weight storage stay strictly local in app filesDir.
 */
class LocalResidualClassifier private constructor(private val context: Context) {

    companion object {
        const val N_BUCKETS = 16_384
        const val NUM_CLASSES = 3
        const val MAX_LEN = 180
        const val DEFAULT_EPOCHS = 150
        const val DEFAULT_LR = 15.0f
        const val DEFAULT_L2 = 1e-3f
        const val SPAM_THRESHOLD = 0.72f

        private const val EPS = 1e-7f
        private const val WEIGHTS_FILE = "local_residual_weights.bin"
        private const val MAGIC = 0x534D5352 // "SMSR"
        private const val FORMAT_VERSION = 1
        private const val ZERO_THRESHOLD = 1e-7f
        private const val MAX_MISSED_PREVIEWS = 5

        @field:SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: LocalResidualClassifier? = null

        fun getInstance(context: Context): LocalResidualClassifier {
            return instance ?: synchronized(this) {
                instance ?: LocalResidualClassifier(context.applicationContext).also { instance = it }
            }
        }

        internal fun stableHash(bytes: ByteArray, numBuckets: Int = N_BUCKETS): Int {
            var h = 0x811c9dc5u
            for (b in bytes) {
                h = h xor (b.toUInt() and 0xFFu)
                h *= 0x01000193u
            }
            return (h.toInt() and 0x7FFFFFFF) % numBuckets
        }

        internal fun extractFeatures(text: String): SparseFeatures {
            val normalized = SmsFeedbackManager.normalize(text)
            val truncated = if (normalized.length > MAX_LEN) {
                normalized.substring(0, MAX_LEN)
            } else {
                normalized
            }
            val len = truncated.length
            if (len < 2) {
                return SparseFeatures(IntArray(0), FloatArray(0))
            }

            val counts = HashMap<Int, Float>()
            for (i in 0 until len - 1) {
                val g2 = truncated.substring(i, i + 2).toByteArray(Charsets.UTF_8)
                val b2 = stableHash(g2)
                counts[b2] = (counts[b2] ?: 0f) + 1f
                if (i + 3 <= len) {
                    val g3 = truncated.substring(i, i + 3).toByteArray(Charsets.UTF_8)
                    val b3 = stableHash(g3)
                    counts[b3] = (counts[b3] ?: 0f) + 1f
                }
            }

            var normSq = 0.0
            for (v in counts.values) {
                normSq += (v * v).toDouble()
            }
            val norm = sqrt(normSq).toFloat()
            if (norm <= 0f) {
                return SparseFeatures(IntArray(0), FloatArray(0))
            }

            val size = counts.size
            val indices = IntArray(size)
            val values = FloatArray(size)
            var idx = 0
            for ((bucket, count) in counts) {
                indices[idx] = bucket
                values[idx] = count / norm
                idx++
            }
            return SparseFeatures(indices, values)
        }

        internal fun softmax(logits: FloatArray): FloatArray {
            var maxVal = logits[0]
            if (logits[1] > maxVal) maxVal = logits[1]
            if (logits[2] > maxVal) maxVal = logits[2]
            val e0 = exp((logits[0] - maxVal).toDouble()).toFloat()
            val e1 = exp((logits[1] - maxVal).toDouble()).toFloat()
            val e2 = exp((logits[2] - maxVal).toDouble()).toFloat()
            val sum = e0 + e1 + e2
            return floatArrayOf(e0 / sum, e1 / sum, e2 / sum)
        }

        internal fun probsToLogits(probs: FloatArray): FloatArray = floatArrayOf(
            ln(probs[0].coerceAtLeast(EPS)),
            ln(probs[1].coerceAtLeast(EPS)),
            ln(probs[2].coerceAtLeast(EPS))
        )

        internal fun argmax(probs: FloatArray): Int {
            var bestIdx = 0
            var bestVal = probs[0]
            if (probs[1] > bestVal) {
                bestVal = probs[1]
                bestIdx = 1
            }
            if (probs[2] > bestVal) {
                bestIdx = 2
            }
            return bestIdx
        }
    }

    private val lock = Any()
    private var loaded = false
    private var weightsMap = HashMap<Int, FloatArray>()

    private fun weightsFile(): File = File(context.filesDir, WEIGHTS_FILE)

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val file = weightsFile()
            val loadedMap = HashMap<Int, FloatArray>()
            if (file.exists() || File("${file.path}.bak").exists()) {
                runCatching {
                    AtomicFile(file).openRead().use { raw ->
                        DataInputStream(BufferedInputStream(raw)).use { dis ->
                            val magic = dis.readInt()
                            val version = dis.readInt()
                            if (magic == MAGIC && version == FORMAT_VERSION) {
                                val count = dis.readInt()
                                if (count in 0..N_BUCKETS) {
                                    for (i in 0 until count) {
                                        val bucket = dis.readInt()
                                        val w0 = dis.readFloat()
                                        val w1 = dis.readFloat()
                                        val w2 = dis.readFloat()
                                        if (bucket in 0 until N_BUCKETS &&
                                            w0.isFinite() && w1.isFinite() && w2.isFinite()
                                        ) {
                                            loadedMap[bucket] = floatArrayOf(w0, w1, w2)
                                        }
                                    }
                                }
                            } else {
                                Log.w("LocalResidualClassifier", "Unexpected weights header: magic=$magic version=$version")
                            }
                        }
                    }
                }.onFailure {
                    Log.e("LocalResidualClassifier", "Failed to load residual weights", it)
                }
            }
            weightsMap = loadedMap
            loaded = true
        }
    }

    private fun persistLocked(map: Map<Int, FloatArray>): Long {
        val file = weightsFile()
        val atomicFile = AtomicFile(file)
        var stream: FileOutputStream? = null
        try {
            stream = atomicFile.startWrite()
            val dos = DataOutputStream(BufferedOutputStream(stream))
            dos.writeInt(MAGIC)
            dos.writeInt(FORMAT_VERSION)
            dos.writeInt(map.size)
            for ((bucket, w) in map) {
                dos.writeInt(bucket)
                dos.writeFloat(w[0])
                dos.writeFloat(w[1])
                dos.writeFloat(w[2])
            }
            dos.flush()
            stream.fd.sync()
            atomicFile.finishWrite(stream)
        } catch (t: Throwable) {
            stream?.let(atomicFile::failWrite)
            throw t
        }
        return if (file.exists()) file.length() else 0L
    }

    fun hasModel(): Boolean {
        ensureLoaded()
        synchronized(lock) {
            return weightsMap.isNotEmpty()
        }
    }

    fun getActiveBucketCount(): Int {
        ensureLoaded()
        synchronized(lock) {
            return weightsMap.size
        }
    }

    fun getStorageBytes(): Long {
        val file = weightsFile()
        return if (file.exists()) file.length() else 0L
    }

    fun applyIfTrained(body: String, baseProbs: FloatArray): FloatArray {
        ensureLoaded()
        val mapSnapshot: Map<Int, FloatArray>
        synchronized(lock) {
            if (weightsMap.isEmpty()) return baseProbs
            mapSnapshot = weightsMap
        }
        val features = extractFeatures(body)
        if (features.indices.isEmpty()) return baseProbs

        val logits = probsToLogits(baseProbs)
        for (k in features.indices.indices) {
            val w = mapSnapshot[features.indices[k]] ?: continue
            val v = features.values[k]
            logits[0] += w[0] * v
            logits[1] += w[1] * v
            logits[2] += w[2] * v
        }
        return softmax(logits)
    }

    fun train(
        entries: List<SmsFeedbackEntry>,
        baseProbsProvider: (String) -> FloatArray,
        epochs: Int = DEFAULT_EPOCHS,
        lr: Float = DEFAULT_LR,
        l2: Float = DEFAULT_L2
    ): LocalTrainingReport {
        val startNs = System.nanoTime()
        val valid = entries.filter { it.text.isNotBlank() && it.label in 0..2 }
        if (valid.isEmpty()) {
            return LocalTrainingReport(
                sampleCount = 0,
                normalCount = 0,
                spamCount = 0,
                otpCount = 0,
                activeBuckets = 0,
                storageBytes = 0L,
                durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                beforeCorrect = 0,
                afterCorrect = 0,
                beforeSpam72 = 0,
                afterSpam72 = 0,
                spamTotal = 0,
                beforeLoss = 0f,
                afterLoss = 0f,
                beforeClassCorrect = IntArray(NUM_CLASSES),
                afterClassCorrect = IntArray(NUM_CLASSES),
                missedSamples = emptyList()
            )
        }

        val n = valid.size
        val labels = IntArray(n)
        val baseLogits = Array(n) { FloatArray(NUM_CLASSES) }
        val rawFeatures = Array(n) { SparseFeatures(IntArray(0), FloatArray(0)) }

        var normalCount = 0
        var spamCount = 0
        var otpCount = 0
        var beforeCorrect = 0
        var beforeSpam72 = 0
        var beforeLossSum = 0.0
        val beforeClassCorrect = IntArray(NUM_CLASSES)

        val bucketToCompact = HashMap<Int, Int>()
        val compactToBucketList = ArrayList<Int>()

        for (i in 0 until n) {
            val entry = valid[i]
            val y = entry.label
            labels[i] = y
            when (y) {
                0 -> normalCount++
                1 -> spamCount++
                2 -> otpCount++
            }

            val baseProbs = baseProbsProvider(entry.text)
            baseLogits[i] = probsToLogits(baseProbs)
            val predBefore = argmax(baseProbs)
            if (predBefore == y) {
                beforeCorrect++
                beforeClassCorrect[y]++
            }
            if (y == 1 && baseProbs[1] >= SPAM_THRESHOLD) {
                beforeSpam72++
            }
            beforeLossSum -= ln(baseProbs[y].coerceAtLeast(EPS)).toDouble()

            val feat = extractFeatures(entry.text)
            rawFeatures[i] = feat
            for (b in feat.indices) {
                if (!bucketToCompact.containsKey(b)) {
                    bucketToCompact[b] = compactToBucketList.size
                    compactToBucketList.add(b)
                }
            }
        }

        val compactSize = compactToBucketList.size
        val compactIndices = Array(n) { i ->
            val f = rawFeatures[i].indices
            IntArray(f.size) { k -> bucketToCompact.getValue(f[k]) }
        }
        val compactValues = Array(n) { i -> rawFeatures[i].values }

        // Bias b is intentionally fixed at 0 to prevent class-prior drift on skewed feedback sets.
        val w0 = FloatArray(compactSize)
        val w1 = FloatArray(compactSize)
        val w2 = FloatArray(compactSize)
        val g0 = FloatArray(compactSize)
        val g1 = FloatArray(compactSize)
        val g2 = FloatArray(compactSize)
        val invN = 1.0f / n.toFloat()
        val logits = FloatArray(NUM_CLASSES)

        for (epoch in 0 until epochs) {
            g0.fill(0f)
            g1.fill(0f)
            g2.fill(0f)

            for (i in 0 until n) {
                val bl = baseLogits[i]
                logits[0] = bl[0]
                logits[1] = bl[1]
                logits[2] = bl[2]
                val idxArr = compactIndices[i]
                val valArr = compactValues[i]
                for (k in idxArr.indices) {
                    val c = idxArr[k]
                    val v = valArr[k]
                    logits[0] += w0[c] * v
                    logits[1] += w1[c] * v
                    logits[2] += w2[c] * v
                }

                val probs = softmax(logits)
                val y = labels[i]
                val d0 = probs[0] - if (y == 0) 1f else 0f
                val d1 = probs[1] - if (y == 1) 1f else 0f
                val d2 = probs[2] - if (y == 2) 1f else 0f

                for (k in idxArr.indices) {
                    val c = idxArr[k]
                    val v = valArr[k]
                    g0[c] += d0 * v
                    g1[c] += d1 * v
                    g2[c] += d2 * v
                }
            }

            for (c in 0 until compactSize) {
                w0[c] -= lr * (g0[c] * invN + l2 * w0[c])
                w1[c] -= lr * (g1[c] * invN + l2 * w1[c])
                w2[c] -= lr * (g2[c] * invN + l2 * w2[c])
            }
        }

        var afterCorrect = 0
        var afterSpam72 = 0
        var afterLossSum = 0.0
        val afterClassCorrect = IntArray(NUM_CLASSES)
        val missedSamples = ArrayList<String>()

        for (i in 0 until n) {
            val bl = baseLogits[i]
            logits[0] = bl[0]
            logits[1] = bl[1]
            logits[2] = bl[2]
            val idxArr = compactIndices[i]
            val valArr = compactValues[i]
            for (k in idxArr.indices) {
                val c = idxArr[k]
                val v = valArr[k]
                logits[0] += w0[c] * v
                logits[1] += w1[c] * v
                logits[2] += w2[c] * v
            }
            val probs = softmax(logits)
            val y = labels[i]
            val pred = argmax(probs)
            if (pred == y) {
                afterCorrect++
                afterClassCorrect[y]++
            } else if (missedSamples.size < MAX_MISSED_PREVIEWS) {
                val preview = SmsFeedbackManager.normalize(valid[i].text).take(36)
                missedSamples.add(
                    "[${SmsFeedbackManager.labelToName(y)}→${SmsFeedbackManager.labelToName(pred)}] $preview"
                )
            }
            if (y == 1 && probs[1] >= SPAM_THRESHOLD) {
                afterSpam72++
            }
            afterLossSum -= ln(probs[y].coerceAtLeast(EPS)).toDouble()
        }

        val newMap = HashMap<Int, FloatArray>()
        for (c in 0 until compactSize) {
            val a = w0[c]
            val b = w1[c]
            val d = w2[c]
            if (abs(a) > ZERO_THRESHOLD || abs(b) > ZERO_THRESHOLD || abs(d) > ZERO_THRESHOLD) {
                newMap[compactToBucketList[c]] = floatArrayOf(a, b, d)
            }
        }

        val storageBytes = synchronized(lock) {
            val bytes = persistLocked(newMap)
            weightsMap = newMap
            loaded = true
            bytes
        }

        val durationMs = (System.nanoTime() - startNs) / 1_000_000L
        return LocalTrainingReport(
            sampleCount = n,
            normalCount = normalCount,
            spamCount = spamCount,
            otpCount = otpCount,
            activeBuckets = newMap.size,
            storageBytes = storageBytes,
            durationMs = durationMs,
            beforeCorrect = beforeCorrect,
            afterCorrect = afterCorrect,
            beforeSpam72 = beforeSpam72,
            afterSpam72 = afterSpam72,
            spamTotal = spamCount,
            beforeLoss = (beforeLossSum / n).toFloat(),
            afterLoss = (afterLossSum / n).toFloat(),
            beforeClassCorrect = beforeClassCorrect,
            afterClassCorrect = afterClassCorrect,
            missedSamples = missedSamples
        )
    }

    fun clear(): Boolean {
        return runCatching {
            synchronized(lock) {
                val file = weightsFile()
                if (file.exists()) file.delete()
                val bak = File("${file.path}.bak")
                if (bak.exists()) bak.delete()
                weightsMap.clear()
                loaded = true
            }
            true
        }.onFailure {
            Log.e("LocalResidualClassifier", "Failed to clear residual weights", it)
        }.getOrDefault(false)
    }

    internal fun resetForTest() {
        synchronized(lock) {
            weightsMap.clear()
            loaded = false
        }
        synchronized(Companion) {
            instance = null
        }
    }
}
