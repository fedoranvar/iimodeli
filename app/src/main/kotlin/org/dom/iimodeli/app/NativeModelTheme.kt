package org.dom.iimodeli.app

import android.app.Activity
import android.app.Application.ActivityLifecycleCallbacks
import android.content.res.Configuration
import android.os.Bundle
import org.dom.iimodeli.provider.ConsentActivity
import org.dom.iimodeli.provider.DownloadConsentActivity
import org.dom.iimodeli.sdk.DownloadControlsActivity

/** Apply the manager's appearance to entry points that render platform views. */
internal class NativeModelTheme : ActivityLifecycleCallbacks {
    override fun onActivityPreCreated(
        activity: Activity,
        savedInstanceState: Bundle?,
    ) {
        if (activity !is ConsentActivity && activity !is DownloadConsentActivity && activity !is DownloadControlsActivity) return
        val dark =
            when (activity.getSharedPreferences("gui", Activity.MODE_PRIVATE).getString("theme", "system")) {
                "light" -> false
                "dark" -> true
                else -> (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            }
        activity.setTheme(if (dark) R.style.DomNativeDark else R.style.DomNativeLight)
    }

    override fun onActivityCreated(
        activity: Activity,
        savedInstanceState: Bundle?,
    ) = Unit

    override fun onActivityStarted(activity: Activity) = Unit

    override fun onActivityResumed(activity: Activity) = Unit

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(
        activity: Activity,
        outState: Bundle,
    ) = Unit

    override fun onActivityDestroyed(activity: Activity) = Unit
}
