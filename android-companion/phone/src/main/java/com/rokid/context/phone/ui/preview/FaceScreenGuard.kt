package com.rokid.context.phone.ui.preview

import android.app.Activity
import android.os.Build
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import java.util.WeakHashMap

/**
 * What the viewer asks of the system while faces (boxes or the People strip) are on screen: keep them out of Android's Recents snapshot, which Forget and Delete all cannot reach. Each call returns the way back.
 * [hideFromRecents] covers the activity; [secure] covers a dialog's own window (the full-screen layer) where the platform needs it. A fake stands in for tests.
 */
interface FaceScreenGuard {
    fun hideFromRecents(): () -> Unit
    fun secure(window: Window?): () -> Unit
}

/** Provided by a test (or a host that wants its own); null means "use the activity this screen is in". */
val LocalFaceScreenGuard = compositionLocalOf<FaceScreenGuard?> { null }

/**
 * The real guard for one activity: from Android 13 the task snapshot is switched off ([Activity.setRecentsScreenshotEnabled]); before that the window is marked FLAG_SECURE for as long as faces are shown. Nested users are counted,
 * so the snapshot comes back only when the last one leaves; a window that was already secure stays secure. The platform has no getter, so "restore" means the default (on). Nothing here throws.
 */
class ActivityFaceScreenGuard(activity: Activity, private val sdk: Int = Build.VERSION.SDK_INT) : FaceScreenGuard {
    /** Weak: this guard is cached per activity, and a strong reference from the cached value to its own key would keep every destroyed activity alive. */
    private val owner = java.lang.ref.WeakReference(activity)
    private val activity: Activity? get() = owner.get()
    private var hidden = 0
    private val secured = WeakHashMap<Window, Int>()
    private val wasSecure = WeakHashMap<Window, Boolean>()

    override fun hideFromRecents(): () -> Unit {
        if (sdk >= 33) {
            if (hidden++ == 0) runCatching { activity?.setRecentsScreenshotEnabled(false) }
            return once { if (--hidden == 0) runCatching { activity?.setRecentsScreenshotEnabled(true) } }
        }
        return secure(activity?.window)
    }

    override fun secure(window: Window?): () -> Unit {
        if (window == null || sdk >= 33) return {}     // from 13 the snapshot switch covers every window of the task
        val n = secured[window] ?: 0
        if (n == 0) { wasSecure[window] = runCatching { window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 }.getOrDefault(false); runCatching { window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) } }
        secured[window] = n + 1
        return once {
            val left = (secured[window] ?: 1) - 1
            if (left <= 0) { secured.remove(window); if (wasSecure.remove(window) != true) runCatching { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) } } else secured[window] = left
        }
    }

    private fun once(f: () -> Unit): () -> Unit { var done = false; return { if (!done) { done = true; f() } } }

    companion object {
        private val guards = WeakHashMap<Activity, ActivityFaceScreenGuard>()
        /** One guard per activity, so the counts are shared by every photo page. */
        internal fun cached(): Int = synchronized(guards) { guards.size }
        fun of(activity: Activity): ActivityFaceScreenGuard = synchronized(guards) { guards.getOrPut(activity) { ActivityFaceScreenGuard(activity) } }
    }
}

private tailrec fun android.content.Context.activity(): Activity? = when (this) { is Activity -> this; is android.content.ContextWrapper -> baseContext.activity(); else -> null }

/** While [shown], keeps this screen out of Recents (the activity, or [dialog]'s own window); undone when [shown] turns false or the screen leaves composition. */
@Composable
fun HideFromRecentsWhile(shown: Boolean, dialog: Boolean = false) {
    val guard = LocalFaceScreenGuard.current ?: LocalContext.current.activity()?.let { remember(it) { ActivityFaceScreenGuard.of(it) } }
    val view = LocalView.current
    DisposableEffect(shown, guard, view) {
        if (!shown || guard == null) return@DisposableEffect onDispose { }
        val undo = if (dialog) guard.secure((view.parent as? DialogWindowProvider)?.window) else guard.hideFromRecents()
        onDispose { undo() }
    }
}
