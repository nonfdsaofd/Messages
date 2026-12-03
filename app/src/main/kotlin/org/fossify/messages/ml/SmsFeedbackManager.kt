package org.fossify.messages.ml

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File

class SmsFeedbackManager private constructor(private val context: Context) {

    companion object {
        private const val FEEDBACK_FILE = "sms_feedback_dataset.jsonl"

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

    private fun normalize(text: String): String = text.trim().replace(Regex("\\s+"), " ")

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val file = feedbackFile()
            if (file.exists()) {
                runCatching {
                    file.forEachLine(Charsets.UTF_8) { line ->
                        if (line.isNotBlank()) {
                            runCatching {
                                val obj = JSONObject(line)
                                val txt = obj.optString("text", "")
                                val lbl = obj.optInt("label", -1)
                                if (txt.isNotEmpty() && lbl in 0..2) {
                                    overrideMap[normalize(txt)] = lbl
                                }
                            }
                        }
                    }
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

    fun recordFeedback(sender: String, body: String, label: Int, modelPred: String) {
        if (body.isBlank() || label !in 0..2) return
        ensureLoaded()
        val key = normalize(body)
        synchronized(lock) {
            overrideMap[key] = label
            val file = feedbackFile()
            val existingLines = if (file.exists()) {
                file.readLines(Charsets.UTF_8).filter { line ->
                    if (line.isBlank()) return@filter false
                    val parsed = runCatching { JSONObject(line).optString("text", "") }.getOrNull()
                    parsed == null || normalize(parsed) != key
                }.toMutableList()
            } else {
                mutableListOf()
            }

            val entry = JSONObject().apply {
                put("text", body.trim())
                put("label", label)
                put("label_name", labelToName(label))
                put("sender", sender)
                put("model_pred", modelPred)
                put("timestamp", System.currentTimeMillis())
            }
            existingLines.add(entry.toString())
            file.writeText(existingLines.joinToString("\n") + "\n", Charsets.UTF_8)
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
            val content = if (file.exists()) file.readText(Charsets.UTF_8) else ""
            return runCatching {
                val output = context.contentResolver.openOutputStream(uri) ?: return -1
                output.use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                }
                overrideMap.size
            }.getOrElse { -1 }
        }
    }
}
