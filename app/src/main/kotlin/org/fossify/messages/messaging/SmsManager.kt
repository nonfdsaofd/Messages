package org.fossify.messages.messaging

import android.telephony.SmsManager
import android.util.Log
import com.klinker.android.send_message.Settings

private const val TAG = "SmsManagerProvider"

private var smsManagerInstance: SmsManager? = null
private var associatedSubId: Int = -1

@Suppress("DEPRECATION")
fun getSmsManager(subId: Int): SmsManager {
    val cached = smsManagerInstance
    if (cached != null && subId == associatedSubId) {
        return cached
    }

    val resolved = if (subId != Settings.DEFAULT_SUBSCRIPTION_ID) {
        try {
            SmsManager.getSmsManagerForSubscriptionId(subId)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to resolve SmsManager for subscriptionId=$subId", e)
            throw e
        }
    } else {
        SmsManager.getDefault()
    }

    smsManagerInstance = resolved
    associatedSubId = subId
    return resolved
}
