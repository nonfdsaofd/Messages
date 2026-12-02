package org.fossify.messages.helpers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config as RoboConfig

@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [34])
class ConfigTest {

    private lateinit var config: Config

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        config = Config(context)
    }

    @Test
    fun defaults_aiAndArchiveEnabled() {
        assertTrue(config.enableAiSpamFilter)
        assertTrue(config.enableAiOtp)
        assertTrue(config.isArchiveAvailable)
        assertTrue(config.isSystemArchiveSupported)
    }

    @Test
    fun isArchiveAvailable_alwaysRemainsTrueForLocalDbFallback() {
        config.isArchiveAvailable = false
        assertTrue(config.isArchiveAvailable)
    }

    @Test
    fun isSystemArchiveSupported_persistsFalse() {
        config.isSystemArchiveSupported = false
        assertFalse(config.isSystemArchiveSupported)
    }

    @Test
    fun customNotifications_addAndRemoveThreadId() {
        config.addCustomNotificationsByThreadId(42L)
        assertTrue(config.customNotifications.contains("42"))
        config.removeCustomNotificationsByThreadId(42L)
        assertFalse(config.customNotifications.contains("42"))
    }
}
