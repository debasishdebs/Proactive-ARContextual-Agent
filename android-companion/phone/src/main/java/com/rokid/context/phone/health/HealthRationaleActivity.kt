package com.rokid.context.phone.health

import android.app.Activity
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView

/** The screen Health Connect opens from its permission dialog ("how is this used"). Plain text: what is read, where it stays, how to remove it. */
class HealthRationaleActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val t = TextView(this).apply {
            setPadding(pad, pad, pad, pad); textSize = 16f
            text = "Proactive Context reads your steps per minute and your walk, run and hike sessions from Health Connect, only when you switch on \"Health Connect labels\" in Settings > Capture schedule.\n\n" +
                "They are used on this phone to check how well the app recognises walking, driving and sitting. They are stored in the app's private folder, never uploaded, and removed by Settings > Delete all or by switching the option off and revoking the permission in Health Connect."
        }
        setContentView(LinearLayout(this).apply { addView(t) })
    }
}
