package org.dom.iimodeli.sdk

import android.os.Build
import android.view.View
import android.view.WindowInsets

/** Platform-only bridge for existing consent/notification activities; Compose uses safeDrawing. */
object DownloadWindow {
    fun applyInsets(view: View) {
        view.setOnApplyWindowInsetsListener { target, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                target.setPadding(32 + bars.left, 48 + bars.top, 32 + bars.right, 32 + bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                target.setPadding(32 + insets.systemWindowInsetLeft, 48 + insets.systemWindowInsetTop, 32 + insets.systemWindowInsetRight, 32 + insets.systemWindowInsetBottom)
            }
            insets
        }
        view.requestApplyInsets()
    }
}
