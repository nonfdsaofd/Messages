package org.fossify.messages.ml

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.Normalizer

class SmsFeedbackManager private constructor(private val context: Context) {

    companion object {
        private const val FEEDBACK_FILE = "sms_feedback_dataset.jsonl"

        // This singleton is constructed with context.applicationContext, never an Activity.
        @field:SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: SmsFeedbackManager? = null

        fun getInstance(context: Context): SmsFeedbackManager {
            return instance ?: synchronized(this) {
                instance ?: SmsFeedbackManager(context.applicationContext).also { instance = it }
            }
        }

        fun labelToName(label: Int): String = when (label) {
            1 -> "spam"
            2 -> "otp"
            else -> "normal"
        }
    }

    private val lock = Any()
    private val overrideMap = HashMap<String, Int>()
    private var loaded = false

    private fun feedbackFile(): File = File(context.filesDir, FEEDBACK_FILE)

    private fun normalize(text: String): String =
        Normalizer.normalize(text.trim().replace(Regex("\\s+"), " "), Normalizer.Form.NFC)

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val file = feedbackFile()
            if (file.exists() || File("${file.path}.bak").exists()) {
                runCatching {
                    AtomicFile(file).openRead().bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            if (line.isNotBlank()) {
                                runCatching {
                                    val obj = JSONObject(line)
                                    val txt = normalize(obj.optString("text", ""))
                                    val lbl = obj.optInt("label", -1)
                                    if (txt.isNotEmpty() && lbl in 0..2) {
                                        overrideMap[txt] = lbl
                                    }
                                }
                            }
                        }
                    }
                }.onFailure {
                    Log.e("SmsFeedbackManager", "Unable to load SMS feedback", it)
                }
            }
            loaded = true
        }
    }

    fun getOverrideLabel(body: String): Int? {
        ensureLoaded()
        synchronized(lock) {
            return overrideMap[normalize(body)]
        }
    }

    /**
     * Saves the latest human label for a normalized message body.
     * The classifier itself only consumes the message body, so its override key deliberately
     * matches the model input rather than the sender. The sender is retained as training metadata.
     * Returns false when persistence fails; in-memory state is changed only after a durable write.
     */
    fun recordFeedback(sender: String, body: String, label: Int, modelPred: String): Boolean {
        if (body.isBlank() || label !in 0..2) return false
        return runCatching {
            ensureLoaded()
            val key = normalize(body)
            synchronized(lock) {
                val file = feedbackFile()
                val hasSavedFile = file.exists() || File("${file.path}.bak").exists()
                val existingLines = if (hasSavedFile) {
                    AtomicFile(file).openRead().bufferedReader(Charsets.UTF_8).use { reader ->
                        reader.readLines().mapNotNull { line ->
                            if (line.isBlank()) return@mapNotNull null
                            runCatching {
                                val obj = JSONObject(line)
                                val text = normalize(obj.optString("text", ""))
                                val savedLabel = obj.optInt("label", -1)
                                if (text.isNotEmpty() && savedLabel in 0..2 && text != key) line else null
                            }.getOrNull()
                        }
                    }
                } else {
                    emptyList()
                }

                val entry = JSONObject().apply {
                    put("text", body.trim())
                    put("label", label)
                    put("label_name", labelToName(label))
                    put("sender", sender)
                    put("model_pred", modelPred)
                    put("timestamp", System.currentTimeMillis())
                }
                val content = (existingLines + entry.toString()).joinToString("\n", postfix = "\n")
                writeAtomically(file, content.toByteArray(Charsets.UTF_8))
                overrideMap[key] = label
            }
            true
        }.onFailure {
            Log.e("SmsFeedbackManager", "Unable to persist SMS feedback", it)
        }.getOrDefault(false)
    }

    private fun writeAtomically(file: File, content: ByteArray) {
        val atomicFile = AtomicFile(file)
        var stream: FileOutputStream? = null
        try {
            stream = atomicFile.startWrite()
            stream.write(content)
            stream.fd.sync()
            atomicFile.finishWrite(stream)
        } catch (error: Throwable) {
            stream?.let(atomicFile::failWrite)
            throw error
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            overrideMap.clear()
            loaded = false
        }
        synchronized(Companion) {
            instance = null
        }
    }

    fun getFeedbackCount(): Int {
        ensureLoaded()
        synchronized(lock) {
            return overrideMap.size
        }
    }

    fun exportToUri(uri: Uri): Int {
        ensureLoaded()
        synchronized(lock) {
            val file = feedbackFile()
            return runCatching {
                val hasSavedFile = file.exists() || File("${file.path}.bak").exists()
                val content = if (hasSavedFile) AtomicFile(file).openRead().use { it.readBytes() } else byteArrayOf()
                val output = context.contentResolver.openOutputStream(uri) ?: return -1
                output.use { out -> out.write(content) }
                overrideMap.size
            }.getOrElse { -1 }
        }
    }
}
