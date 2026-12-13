package com.rokid.context.phone.hub

import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** WP-E: the restore notification (placeholder wording, reuses the hub channel) and its in-app twin when notifications are off. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class PlaceRestoreNoticeTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val nm get() = app.getSystemService(NotificationManager::class.java)

    @Test fun theNotificationCarriesTheOneWordingConstantOnTheHubChannel() {
        val n = ContextHubService.restoreNotification(app)
        assertEquals(ContextHubService.RESTORE_PLACE_TEXT, n.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
        assertEquals("Tap to restore place cards", ContextHubService.RESTORE_PLACE_TEXT) // PLACEHOLDER pending owner approval D26
        assertEquals("hub", n.channelId)
    }

    @Test fun postedAndClearedWithTheRow() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(nm).setNotificationsEnabled(true)
        ContextHubService.onRestoreNeeded(app, true)
        assertTrue(ContextHubService.restoreNeeded.value)
        assertEquals(1, shadowOf(nm).activeNotifications.count { it.id == ContextHubService.RESTORE_NOTIFICATION_ID })
        ContextHubService.onRestoreNeeded(app, false)
        assertFalse(ContextHubService.restoreNeeded.value)
        assertEquals(0, shadowOf(nm).activeNotifications.count { it.id == ContextHubService.RESTORE_NOTIFICATION_ID })
    }

    @Test fun notificationsDisabledStillRaisesTheInAppRow() {
        shadowOf(nm).setNotificationsEnabled(false)
        ContextHubService.onRestoreNeeded(app, true)
        assertTrue("the in-app action stands even with notifications off", ContextHubService.restoreNeeded.value)
        assertEquals("and nothing is posted", 0, shadowOf(nm).activeNotifications.size)
        ContextHubService.onRestoreNeeded(app, false)
    }
}
