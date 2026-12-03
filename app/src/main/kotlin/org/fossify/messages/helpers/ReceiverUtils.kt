package org.fossify.messages.helpers

import android.content.Context
import org.fossify.commons.extensions.getMyContactsCursor
import org.fossify.commons.helpers.ContactLookupResult
import org.fossify.commons.helpers.SimpleContactsHelper
import org.fossify.messages.extensions.config
import org.fossify.messages.ml.SmsAiClassifier
import org.fossify.messages.ml.SmsCategory

object ReceiverUtils {
    const val AI_SPAM_ARCHIVE_THRESHOLD = 0.72f

    fun isMessageFilteredOut(context: Context, body: String): Boolean {
        for (blockedKeyword in context.config.blockedKeywords) {
            if (body.contains(blockedKeyword, ignoreCase = true)) {
                return true
            }
        }

        return false
    }

    fun shouldArchiveAsAiSpam(context: Context, address: String, body: String): Boolean {
        if (!context.config.enableAiSpamFilter || body.isBlank()) {
            return false
        }

        val isSavedContact = if (address.isNotBlank()) {
            context.getMyContactsCursor(favoritesOnly = false, withPhoneNumbersOnly = true).use {
                it != null && SimpleContactsHelper(context).existsSync(address, it) == ContactLookupResult.Found
            }
        } else {
            false
        }
        if (isSavedContact) {
            return false
        }

        val res = SmsAiClassifier.getInstance(context).classify(body)
        return res.category == SmsCategory.SPAM && res.spamProb >= AI_SPAM_ARCHIVE_THRESHOLD
    }
}
