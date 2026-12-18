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

data class SmsFeedbackEntry(
    val key: String,
    val text: String,
    val label: Int,
    val sender: String,
    val modelPred: String,
    val timestamp: Long
)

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

        internal fun normalize(text: String): String =
            Normalizer.normalize(text.trim().replace(Regex("\\s+"), " "), Normalizer.Form.NFC)
    }

    private val lock = Any()
    private val overrideMap = HashMap<String, Int>()
    private val entriesMap = LinkedHashMap<String, SmsFeedbackEntry>()
    private var loaded = false

    private fun feedbackFile(): File = File(context.filesDir, FEEDBACK_FILE)

    private fun parseLine(line: String): SmsFeedbackEntry? {
        if (line.isBlank()) return null
        return runCatching {
            val obj = JSONObject(line)
            val rawText = obj.optString("text", "").trim()
            val key = normalize(rawText)
            val lbl = obj.optInt("label", -1)
            if (key.isEmpty() || lbl !in 0..2) return@runCatching null
            SmsFeedbackEntry(
                key = key,
                text = rawText,
                label = lbl,
                sender = obj.optString("sender", ""),
                modelPred = obj.optString("model_pred", ""),
                timestamp = obj.optLong("timestamp", 0L)
            )
        }.getOrNull()
    }

    private fun entryToJson(entry: SmsFeedbackEntry): String = JSONObject().apply {
        put("text", entry.text)
        put("label", entry.label)
        put("label_name", labelToName(entry.label))
        put("sender", entry.sender)
        put("model_pred", entry.modelPred)
        put("timestamp", entry.timestamp)
    }.toString()

    private fun persistEntriesLocked(file: File, entries: Collection<SmsFeedbackEntry>) {
        val content = if (entries.isEmpty()) {
            ""
        } else {
            entries.joinToString("\n", postfix = "\n") { entryToJson(it) }
        }
        writeAtomically(file, content.toByteArray(Charsets.UTF_8))
    }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val file = feedbackFile()
            if (file.exists() || File("${file.path}.bak").exists()) {
                runCatching {
                    AtomicFile(file).openRead().bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            val parsed = parseLine(line) ?: return@forEach
                            overrideMap[parsed.key] = parsed.label
                            entriesMap.remove(parsed.key)
                            entriesMap[parsed.key] = parsed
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

    fun getAllEntries(): List<SmsFeedbackEntry> {
        ensureLoaded()
        synchronized(lock) {
            return entriesMap.values.sortedByDescending { it.timestamp }
        }
    }

    fun getNewCountSince(timestamp: Long): Int {
        ensureLoaded()
        synchronized(lock) {
            if (timestamp <= 0L) return entriesMap.size
            return entriesMap.values.count { it.timestamp > timestamp }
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
            val newEntry = SmsFeedbackEntry(
                key = key,
                text = body.trim(),
                label = label,
                sender = sender,
                modelPred = modelPred,
                timestamp = System.currentTimeMillis()
            )
            synchronized(lock) {
                val updated = LinkedHashMap(entriesMap)
                updated.remove(key)
                updated[key] = newEntry
                persistEntriesLocked(feedbackFile(), updated.values)
                entriesMap.clear()
                entriesMap.putAll(updated)
                overrideMap[key] = label
            }
            true
        }.onFailure {
            Log.e("SmsFeedbackManager", "Unable to persist SMS feedback", it)
        }.getOrDefault(false)
    }

    fun removeFeedback(body: String): SmsFeedbackEntry? {
        if (body.isBlank()) return null
        ensureLoaded()
        val key = normalize(body)
        return runCatching {
            synchronized(lock) {
                val existing = entriesMap[key] ?: return null
                val updated = LinkedHashMap(entriesMap)
                updated.remove(key)
                persistEntriesLocked(feedbackFile(), updated.values)
                entriesMap.remove(key)
                overrideMap.remove(key)
                existing
            }
        }.onFailure {
            Log.e("SmsFeedbackManager", "Unable to remove SMS feedback", it)
        }.getOrNull()
    }

    fun removeFeedbackBatch(bodies: List<String>): Int {
        if (bodies.isEmpty()) return 0
        ensureLoaded()
        val keys = bodies.filter { it.isNotBlank() }.map { normalize(it) }.toSet()
        if (keys.isEmpty()) return 0
        return runCatching {
            synchronized(lock) {
                val removedKeys = keys.filter { entriesMap.containsKey(it) }
                if (removedKeys.isEmpty()) return 0
                val updated = LinkedHashMap(entriesMap)
                removedKeys.forEach { updated.remove(it) }
                persistEntriesLocked(feedbackFile(), updated.values)
                removedKeys.forEach {
                    entriesMap.remove(it)
                    overrideMap.remove(it)
                }
                removedKeys.size
            }
        }.onFailure {
            Log.e("SmsFeedbackManager", "Unable to batch remove SMS feedback", it)
        }.getOrDefault(0)
    }

    fun restoreEntry(entry: SmsFeedbackEntry): Boolean {
        if (entry.text.isBlank() || entry.label !in 0..2) return false
        return runCatching {
            ensureLoaded()
            val key = normalize(entry.text)
            val normalizedEntry = entry.copy(key = key)
            synchronized(lock) {
                val updated = LinkedHashMap(entriesMap)
                updated.remove(key)
                updated[key] = normalizedEntry
                persistEntriesLocked(feedbackFile(), updated.values)
                entriesMap.clear()
                entriesMap.putAll(updated)
                overrideMap[key] = normalizedEntry.label
            }
            true
        }.onFailure {
            Log.e("SmsFeedbackManager", "Unable to restore SMS feedback", it)
        }.getOrDefault(false)
    }

    fun clearAll(): Boolean {
        return runCatching {
            ensureLoaded()
            synchronized(lock) {
                persistEntriesLocked(feedbackFile(), emptyList())
                entriesMap.clear()
                overrideMap.clear()
            }
            true
        }.onFailure {
            Log.e("SmsFeedbackManager", "Unable to clear SMS feedback", it)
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
            entriesMap.clear()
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
