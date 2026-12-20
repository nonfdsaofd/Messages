package org.fossify.messages.ml

import android.annotation.SuppressLint
import android.content.Context
import android.util.AtomicFile
import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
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

data class BaseValSample(
    val text: String,
    val label: Int
)

data class LocalTrainingReport(
    val sampleCount: Int,
    val normalCount: Int,
    val spamCount: Int,
    val otpCount: Int,
    val activeBuckets: Int,
    val storageBytes: Long,
    val durationMs: Long,
    val selectedAlpha: Float,
    val beforeCorrect: Int,
    val afterCorrect: Int,
    val beforeSpam72: Int,
    val afterSpam72: Int,
    val spamTotal: Int,
    val beforeLoss: Float,
    val afterLoss: Float,
    val beforeClassCorrect: IntArray,
    val afterClassCorrect: IntArray,
    val missedSamples: List<String>,
    val baseValCount: Int = 0,
    val baseValBeforeAcc: Float = 0f,
    val baseValAfterAcc: Float = 0f,
    val baseValBeforeMacroF1: Float = 0f,
    val baseValAfterMacroF1: Float = 0f,
    val baseValBeforeFp72: Int = 0,
    val baseValAfterFp72: Int = 0
)

internal class SparseFeatures(
    val indices: IntArray,
    val values: FloatArray
)

private data class ValMetrics(
    val acc: Float,
    val macroF1: Float,
    val fp72: Int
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
 * When a stratified read-only base validation set (`base_val.jsonl`) is available,
 * the trainer sweeps [ALPHA_CANDIDATES] and automatically folds the largest alpha
 * meeting `dFP <= 1 && dMacroF1 >= -0.003` into the persisted weights.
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
        const val BASE_VAL_ASSET = "base_val.jsonl"
        val ALPHA_CANDIDATES = floatArrayOf(0.0f, 0.25f, 0.5f, 0.75f, 1.0f)
        const val MAX_ALLOWED_FP_INCREASE = 1
        const val MAX_ALLOWED_F1_DROP = 0.003f

        private const val EPS = 1e-7f
        internal const val WEIGHTS_FILE = "local_residual_weights.bin"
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
    @Volatile
    private var loaded = false
    @Volatile
    private var weightsMap: Map<Int, FloatArray> = emptyMap()

    private fun weightsFile(): File = File(context.filesDir, WEIGHTS_FILE)

    fun loadBaseValFromAssets(): List<BaseValSample> {
        return try {
            val result = ArrayList<BaseValSample>()
            context.assets.open(BASE_VAL_ASSET).bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    if (line.isBlank()) return@forEach
                    val obj = JSONObject(line)
                    val txt = obj.optString("text", "").trim()
                    val lbl = obj.optInt("label", -1)
                    if (txt.isNotEmpty() && lbl in 0..2) {
                        result.add(BaseValSample(txt, lbl))
                    }
                }
            }
            result
        } catch (e: IOException) {
            Log.w("LocalResidualClassifier", "base_val.jsonl not available: ${e.message}")
            emptyList()
        } catch (e: JSONException) {
            Log.e("LocalResidualClassifier", "Malformed base_val.jsonl", e)
            throw e
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val file = weightsFile()
            val loadedMap = HashMap<Int, FloatArray>()
            if (file.exists() || File("${file.path}.bak").exists()) {
                try {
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
                } catch (e: IOException) {
                    Log.e("LocalResidualClassifier", "Failed to load residual weights", e)
                    throw e
                }
            }
            weightsMap = loadedMap.toMap()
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
        val mapSnapshot = weightsMap
        if (mapSnapshot.isEmpty()) return baseProbs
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

    private fun evalBaseVal(
        baseLogits: Array<FloatArray>,
        feats: Array<SparseFeatures>,
        labels: IntArray,
        weights: Map<Int, FloatArray>,
        alpha: Float
    ): ValMetrics {
        val n = labels.size
        if (n == 0) return ValMetrics(0f, 0f, 0)
        val tp = IntArray(NUM_CLASSES)
        val fp = IntArray(NUM_CLASSES)
        val fn = IntArray(NUM_CLASSES)
        var correct = 0
        var fp72 = 0
        val logits = FloatArray(NUM_CLASSES)

        for (i in 0 until n) {
            val bl = baseLogits[i]
            logits[0] = bl[0]
            logits[1] = bl[1]
            logits[2] = bl[2]
            if (alpha > 0f && weights.isNotEmpty()) {
                val f = feats[i]
                for (k in f.indices.indices) {
                    val w = weights[f.indices[k]] ?: continue
                    val v = f.values[k] * alpha
                    logits[0] += w[0] * v
                    logits[1] += w[1] * v
                    logits[2] += w[2] * v
                }
            }
            val probs = softmax(logits)
            val y = labels[i]
            val pred = argmax(probs)
            if (pred == y) {
                correct++
                tp[y]++
            } else {
                fp[pred]++
                fn[y]++
            }
            if (y == 0 && probs[1] >= SPAM_THRESHOLD) {
                fp72++
            }
        }

        var f1Sum = 0.0
        var f1Classes = 0
        for (c in 0 until NUM_CLASSES) {
            val totalC = tp[c] + fp[c] + fn[c]
            if (totalC == 0) continue
            val p = if (tp[c] + fp[c] > 0) tp[c].toDouble() / (tp[c] + fp[c]) else 0.0
            val r = if (tp[c] + fn[c] > 0) tp[c].toDouble() / (tp[c] + fn[c]) else 0.0
            val f1 = if (p + r > 0.0) 2.0 * p * r / (p + r) else 0.0
            f1Sum += f1
            f1Classes++
        }
        val macroF1 = if (f1Classes > 0) (f1Sum / f1Classes).toFloat() else 0f
        return ValMetrics(correct.toFloat() / n.toFloat(), macroF1, fp72)
    }

    fun train(
        entries: List<SmsFeedbackEntry>,
        baseProbsProvider: (String) -> FloatArray,
        epochs: Int = DEFAULT_EPOCHS,
        lr: Float = DEFAULT_LR,
        l2: Float = DEFAULT_L2,
        baseValSamples: List<BaseValSample> = emptyList()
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
                selectedAlpha = 1.0f,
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

        val rawMap = HashMap<Int, FloatArray>()
        for (c in 0 until compactSize) {
            val a = w0[c]
            val b = w1[c]
            val d = w2[c]
            if (abs(a) > ZERO_THRESHOLD || abs(b) > ZERO_THRESHOLD || abs(d) > ZERO_THRESHOLD) {
                rawMap[compactToBucketList[c]] = floatArrayOf(a, b, d)
            }
        }

        // Auto-select alpha using the read-only base validation set when provided.
        var selectedAlpha = 1.0f
        var bvBefore = ValMetrics(0f, 0f, 0)
        var bvAfter = ValMetrics(0f, 0f, 0)
        val validBv = baseValSamples.filter { it.text.isNotBlank() && it.label in 0..2 }
        if (validBv.isNotEmpty()) {
            val bvN = validBv.size
            val bvLabels = IntArray(bvN) { validBv[it].label }
            val bvBaseLogits = Array(bvN) { probsToLogits(baseProbsProvider(validBv[it].text)) }
            val bvFeats = Array(bvN) { extractFeatures(validBv[it].text) }

            bvBefore = evalBaseVal(bvBaseLogits, bvFeats, bvLabels, emptyMap(), 0f)
            selectedAlpha = 0f
            bvAfter = bvBefore
            for (cand in ALPHA_CANDIDATES) {
                if (cand == 0f) continue
                val m = evalBaseVal(bvBaseLogits, bvFeats, bvLabels, rawMap, cand)
                val fpDelta = m.fp72 - bvBefore.fp72
                val f1Delta = m.macroF1 - bvBefore.macroF1
                if (fpDelta <= MAX_ALLOWED_FP_INCREASE && f1Delta >= -MAX_ALLOWED_F1_DROP) {
                    selectedAlpha = cand
                    bvAfter = m
                }
            }
        }

        // Fold selectedAlpha directly into persisted weights so inference needs zero extra multiply.
        val finalMap = HashMap<Int, FloatArray>()
        if (selectedAlpha > 0f) {
            for ((bucket, w) in rawMap) {
                val a = w[0] * selectedAlpha
                val b = w[1] * selectedAlpha
                val d = w[2] * selectedAlpha
                if (abs(a) > ZERO_THRESHOLD || abs(b) > ZERO_THRESHOLD || abs(d) > ZERO_THRESHOLD) {
                    finalMap[bucket] = floatArrayOf(a, b, d)
                }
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
            val f = rawFeatures[i]
            for (k in f.indices.indices) {
                val w = finalMap[f.indices[k]] ?: continue
                val v = f.values[k]
                logits[0] += w[0] * v
                logits[1] += w[1] * v
                logits[2] += w[2] * v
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

        val storageBytes = synchronized(lock) {
            val bytes = persistLocked(finalMap)
            weightsMap = finalMap.toMap()
            loaded = true
            bytes
        }

        val durationMs = (System.nanoTime() - startNs) / 1_000_000L
        return LocalTrainingReport(
            sampleCount = n,
            normalCount = normalCount,
            spamCount = spamCount,
            otpCount = otpCount,
            activeBuckets = finalMap.size,
            storageBytes = storageBytes,
            durationMs = durationMs,
            selectedAlpha = selectedAlpha,
            beforeCorrect = beforeCorrect,
            afterCorrect = afterCorrect,
            beforeSpam72 = beforeSpam72,
            afterSpam72 = afterSpam72,
            spamTotal = spamCount,
            beforeLoss = (beforeLossSum / n).toFloat(),
            afterLoss = (afterLossSum / n).toFloat(),
            beforeClassCorrect = beforeClassCorrect,
            afterClassCorrect = afterClassCorrect,
            missedSamples = missedSamples,
            baseValCount = validBv.size,
            baseValBeforeAcc = bvBefore.acc,
            baseValAfterAcc = bvAfter.acc,
            baseValBeforeMacroF1 = bvBefore.macroF1,
            baseValAfterMacroF1 = bvAfter.macroF1,
            baseValBeforeFp72 = bvBefore.fp72,
            baseValAfterFp72 = bvAfter.fp72
        )
    }

    fun clear(): Boolean {
        return try {
            synchronized(lock) {
                val file = weightsFile()
                val fileDeleted = !file.exists() || file.delete()
                if (!fileDeleted) {
                    Log.w("LocalResidualClassifier", "Failed to delete weights file: ${file.path}")
                }
                val bak = File("${file.path}.bak")
                val bakDeleted = !bak.exists() || bak.delete()
                if (!bakDeleted) {
                    Log.w("LocalResidualClassifier", "Failed to delete backup weights file: ${bak.path}")
                }
                weightsMap = emptyMap()
                loaded = true
                fileDeleted && bakDeleted
            }
        } catch (e: Exception) {
            Log.e("LocalResidualClassifier", "Failed to clear residual weights", e)
            false
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            weightsMap = emptyMap()
            loaded = false
        }
        synchronized(Companion) {
            instance = null
        }
    }
}
