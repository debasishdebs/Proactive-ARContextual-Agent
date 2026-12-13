package com.rokid.context.phone.hub

import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class PhonePausedNotifierTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val nm get() = shadowOf(app.getSystemService(NotificationManager::class.java))

    @Test fun oneQuietNotificationWithNoContentIsPostedAndCleared() {
        val n = PhonePausedNotifier(app)
        n.blocked(); n.blocked()
        assertEquals("the fixed id keeps it one notification", 1, nm.allNotifications.size)
        val ex = nm.allNotifications.single().extras
        val text = "${ex.getCharSequence("android.title")} ${ex.getCharSequence("android.text")}"
        assertTrue(text.contains("paused") && text.contains("resume"))
        assertEquals(PhonePausedNotifier.TIMEOUT_MS, nm.allNotifications.single().timeoutAfter)
        n.cleared()
        assertEquals(0, nm.allNotifications.size)
    }
}
