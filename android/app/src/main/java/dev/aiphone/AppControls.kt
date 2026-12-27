package dev.aiphone

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import org.json.JSONObject

// Retain the existing allowlist on upgrade, with launch-only authority.
internal const val LAUNCH_APPS = "control_apps"

internal fun Context.canLaunchPackage(pkg: String) = pkg != packageName &&
    pkg !in setOf("android", "com.android.settings", "com.android.systemui",
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.packageinstaller", "com.google.android.packageinstaller")

/** Android receives no URI, extras or model-supplied component. Never inspect the destination. */
internal fun Context.openApp(pkg: String): JSONObject {
    fun error(code: String) = JSONObject().put("error", code)
    if (!canLaunchPackage(pkg) ||
        pkg !in preferences(this).getStringSet(LAUNCH_APPS, emptySet()).orEmpty()) {
        return error("permission_denied")
    }
    val launch = packageManager.getLaunchIntentForPackage(pkg) ?: return error("app_unavailable")
    if (launch.component?.packageName != pkg) return error("app_unavailable")
    if (locked()) return error("locked")
    return try {
        startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        JSONObject().put("requested", true)
    } catch (_: ActivityNotFoundException) {
        error("app_unavailable")
    }
}
