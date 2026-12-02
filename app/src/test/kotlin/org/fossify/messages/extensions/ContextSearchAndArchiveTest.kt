package org.fossify.messages.extensions

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ContextSearchAndArchiveTest {

    @Test
    fun shouldUnarchive_respectsKeepConversationsArchived() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.config.keepConversationsArchived = false
        assertTrue(context.shouldUnarchive())

        context.config.keepConversationsArchived = true
        assertFalse(context.shouldUnarchive())
    }

    @Test
    fun searchSystemSmsPage_emptyProviderDoesNotCrash() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val (rows, hasMore) = context.searchSystemSmsPage("验证码", limit = 50)
        assertTrue(rows.isEmpty())
        assertFalse(hasMore)
    }
}
