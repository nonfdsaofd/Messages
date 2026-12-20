package org.fossify.messages.helpers

import android.net.Uri
import android.util.Log
import android.util.Xml
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import org.fossify.commons.extensions.showErrorToast
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isUpsideDownCakePlus
import org.fossify.messages.activities.SimpleActivity
import org.fossify.messages.dialogs.ImportMessagesDialog
import org.fossify.messages.extensions.config
import org.fossify.messages.models.BackupType
import org.fossify.messages.models.ImportResult
import org.fossify.messages.models.MessagesBackup
import org.fossify.messages.models.MmsBackup
import org.fossify.messages.models.SmsBackup
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream

class MessagesImporter(private val activity: SimpleActivity) {

    companion object {
        private const val TAG = "MessagesImporter"
    }

    private val messageWriter = MessagesWriter(activity)
    private val config = activity.config
    private var messagesImported = 0
    private var messagesFailed = 0

    fun importMessages(uri: Uri) {
        try {
            val fileType = activity.contentResolver.getType(uri).orEmpty()
            val isXml =
                isXmlMimeType(fileType) || (uri.path?.endsWith("txt") == true && isFileXml(uri))
            if (isXml) {
                activity.toast(org.fossify.commons.R.string.importing)
                val stream = checkNotNull(getInputStreamFromUri(uri)) {
                    "Unable to open XML backup input stream: $uri"
                }
                stream.importXml()
            } else {
                importJson(uri)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to import messages from $uri", e)
            activity.showErrorToast(e)
        }
    }

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private fun importJson(uri: Uri) {
        try {
            val inputStream = checkNotNull(activity.contentResolver.openInputStream(uri)) {
                "Unable to open JSON backup input stream: $uri"
            }
            val deserializedList = inputStream.buffered().use { stream ->
                Json.decodeFromStream<List<MessagesBackup>>(stream)
            }

            if (deserializedList.isEmpty()) {
                activity.toast(org.fossify.commons.R.string.no_entries_for_importing)
                return
            }

            val messages = if (isUpsideDownCakePlus()) {
                deserializedList.map { message ->
                    // workaround for messages not being imported on Android 14 when the device
                    // has a different subscriptionId (see #191)
                    when (message) {
                        is SmsBackup -> message.copy(subscriptionId = -1)
                        is MmsBackup -> message.copy(subscriptionId = -1)
                    }
                }
            } else {
                deserializedList
            }

            ImportMessagesDialog(activity, messages)
        } catch (e: SerializationException) {
            Log.w(TAG, "Invalid JSON backup format: $uri", e)
            activity.toast(org.fossify.commons.R.string.invalid_file_format)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Invalid JSON backup argument: $uri", e)
            activity.toast(org.fossify.commons.R.string.invalid_file_format)
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error importing JSON backup: $uri", e)
            activity.showErrorToast(e)
        }
    }

    fun restoreMessages(messagesBackup: List<MessagesBackup>, callback: (ImportResult) -> Unit) {
        ensureBackgroundThread {
            try {
                messagesBackup.forEach { message ->
                    try {
                        if (message.backupType == BackupType.SMS && config.importSms) {
                            messageWriter.writeSmsMessage(message as SmsBackup)
                            messagesImported++
                        } else if (message.backupType == BackupType.MMS && config.importMms) {
                            messageWriter.writeMmsMessage(message as MmsBackup)
                            messagesImported++
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to restore message of type ${message.backupType}", e)
                        activity.showErrorToast(e)
                        messagesFailed++
                    }
                }

                messageWriter.fixConversationDates()
                refreshConversations()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to complete message restore", e)
                activity.showErrorToast(e)
            }

            callback.invoke(
                when {
                    messagesImported == 0 && messagesFailed == 0 -> ImportResult.IMPORT_NOTHING_NEW
                    messagesFailed > 0 && messagesImported > 0 -> ImportResult.IMPORT_PARTIAL
                    messagesFailed > 0 -> ImportResult.IMPORT_FAIL
                    else -> ImportResult.IMPORT_OK
                }
            )
        }
    }

    private fun InputStream.importXml() {
        try {
            bufferedReader().use { reader ->
                val xmlParser = Xml.newPullParser().apply {
                    setInput(reader)
                }

                xmlParser.nextTag()
                xmlParser.require(XmlPullParser.START_TAG, null, "smses")

                var depth = 1
                while (depth != 0) {
                    when (xmlParser.next()) {
                        XmlPullParser.END_TAG -> depth--
                        XmlPullParser.START_TAG -> depth++
                    }

                    if (xmlParser.eventType != XmlPullParser.START_TAG) {
                        continue
                    }

                    try {
                        if (xmlParser.name == "sms") {
                            if (config.importSms) {
                                val message = xmlParser.readSms()
                                messageWriter.writeSmsMessage(message)
                                messagesImported++
                            } else {
                                xmlParser.skip()
                            }
                        } else {
                            xmlParser.skip()
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to import XML SMS entry", e)
                        activity.showErrorToast(e)
                        messagesFailed++
                    }
                }
                refreshConversations()
            }
            when {
                messagesFailed > 0 && messagesImported > 0 -> {
                    activity.toast(org.fossify.commons.R.string.importing_some_entries_failed)
                }

                messagesFailed > 0 -> activity.toast(org.fossify.commons.R.string.importing_failed)
                else -> activity.toast(org.fossify.commons.R.string.importing_successful)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Invalid XML backup format", e)
            activity.toast(org.fossify.commons.R.string.invalid_file_format)
        }
    }

    private fun XmlPullParser.readSms(): SmsBackup {
        require(XmlPullParser.START_TAG, null, "sms")

        return SmsBackup(
            subscriptionId = 0,
            address = getAttributeValue(null, "address"),
            body = getAttributeValue(null, "body"),
            date = getAttributeValue(null, "date").toLong(),
            dateSent = getAttributeValue(null, "date").toLong(),
            locked = getAttributeValue(null, "locked").toInt(),
            protocol = getAttributeValue(null, "protocol"),
            read = getAttributeValue(null, "read").toInt(),
            status = getAttributeValue(null, "status").toInt(),
            type = getAttributeValue(null, "type").toInt(),
            serviceCenter = getAttributeValue(null, "service_center")
        )
    }

    private fun XmlPullParser.skip() {
        if (eventType != XmlPullParser.START_TAG) {
            throw IllegalStateException("Expected START_TAG when skipping XML element, got $eventType")
        }
        var depth = 1
        while (depth != 0) {
            when (next()) {
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.START_TAG -> depth++
            }
        }
    }

    private fun getInputStreamFromUri(uri: Uri): InputStream? {
        return try {
            activity.contentResolver.openInputStream(uri)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to open input stream for $uri", e)
            null
        }
    }

    private fun isFileXml(uri: Uri): Boolean {
        val inputStream = getInputStreamFromUri(uri)
        return inputStream?.bufferedReader()?.use { reader ->
            reader.readLine()?.startsWith("<?xml") == true
        } == true
    }

    private fun isXmlMimeType(mimeType: String): Boolean {
        return mimeType.equals("application/xml", ignoreCase = true)
                || mimeType.equals(other = "text/xml", ignoreCase = true)
    }
}
