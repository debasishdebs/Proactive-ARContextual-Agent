package com.rokid.context.phone.ui.preview

import android.app.Activity
import android.view.WindowManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = android.app.Application::class)
class FaceScreenGuardTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).create().get()
    private fun secure() = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    @Test fun beforeAndroid13TheWindowIsSecureOnlyWhileFacesAreShownAndCountsNest() {
        val g = ActivityFaceScreenGuard(activity, sdk = 31)
        assertFalse(secure())
        val a = g.hideFromRecents(); val b = g.hideFromRecents(); assertTrue(secure())
        a(); a(); assertTrue("one user is left (and a double undo counts once)", secure())
        b(); assertFalse(secure())
    }

    @Test fun aWindowThatWasAlreadySecureStaysSecure() {
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val g = ActivityFaceScreenGuard(activity, sdk = 30); g.hideFromRecents()()
        assertTrue(secure())
    }

    @Test fun aDialogWindowIsSecuredAndRestoredBeforeAndroid13() {
        val w = android.app.Dialog(activity).window!!
        val g = ActivityFaceScreenGuard(activity, sdk = 31); val undo = g.secure(w)
        assertTrue(w.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0); undo()
        assertEquals(0, w.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
    }

    @Test fun fromAndroid13NoWindowFlagIsUsedAndAMissingWindowIsIgnored() {
        val g = ActivityFaceScreenGuard(activity, sdk = 34)
        g.secure(activity.window)(); assertFalse(secure()); g.secure(null)()
        val undo = g.hideFromRecents(); assertFalse(secure()); undo()
    }

    // G1: the per-activity cache must not keep destroyed activities alive
    @Test fun destroyedActivitiesAreNotRetainedByTheGuardCache() {
        val refs = (1..5).map {
            val c = Robolectric.buildActivity(Activity::class.java).create()
            val a = c.get(); val guard = ActivityFaceScreenGuard.of(a); guard.hideFromRecents()()
            c.destroy(); java.lang.ref.WeakReference(a)
        }
        repeat(10) { System.gc(); Thread.sleep(50) }
        assertEquals("no guard is left cached for a collected activity", 0, ActivityFaceScreenGuard.cached())
        assertTrue(refs.all { it.get() == null })
    }
}
