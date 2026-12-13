package io.github.openpause.core.permissions

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.content.edit
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import io.github.openpause.service.accessibility.OpenPauseAccessibilityService

data class RequiredPermissionStatus(
    val accessibilityEnabled: Boolean,
    val overlayEnabled: Boolean,
    val usageAccessEnabled: Boolean,
    val backgroundUnrestricted: Boolean,
) {
    val allGranted: Boolean =
        accessibilityEnabled && overlayEnabled && usageAccessEnabled && backgroundUnrestricted
}

object PermissionChecker {
    fun status(context: Context): RequiredPermissionStatus = RequiredPermissionStatus(
        accessibilityEnabled = isAccessibilityServiceEnabled(context),
        overlayEnabled = Settings.canDrawOverlays(context),
        usageAccessEnabled = isUsageAccessGranted(context),
        backgroundUnrestricted = isIgnoringBatteryOptimizations(context) &&
            (!isXiaomi || autostartReviewed(context)),
    )

    /**
     * Xiaomi (also Redmi and POCO) force-stops apps it has not been told to leave alone, and
     * Android switches off the accessibility service of a force-stopped app for good.
     */
    val isXiaomi: Boolean = Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)

    fun isIgnoringBatteryOptimizations(context: Context): Boolean =
        context.getSystemService<PowerManager>()?.isIgnoringBatteryOptimizations(context.packageName) == true

    @SuppressLint("BatteryLife") // Sideloaded, not on Google Play; see the manifest.
    fun batteryOptimizationIntent(context: Context): Intent = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        "package:${context.packageName}".toUri(),
    )

    /** Opens Xiaomi's autostart list, or the app's info page (which has the same switch) if that moved. */
    // ponytail: Xiaomi exposes no API to read the autostart switch, so opening the page counts as done.
    fun openAutostartSettings(context: Context) {
        val autostart = Intent().setComponent(
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
        )
        val appInfo = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            "package:${context.packageName}".toUri(),
        )
        val opened = listOf(autostart, appInfo).any { runCatching { context.startActivity(it) }.isSuccess }
        if (opened) setupPrefs(context).edit { putBoolean(KeyAutostartReviewed, true) }
    }

    private fun autostartReviewed(context: Context): Boolean =
        setupPrefs(context).getBoolean(KeyAutostartReviewed, false)

    private fun setupPrefs(context: Context) =
        context.getSharedPreferences("open_pause_setup", Context.MODE_PRIVATE)

    private const val KeyAutostartReviewed = "autostart_reviewed"

    fun accessibilitySettingsIntent(): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

    fun overlaySettingsIntent(context: Context): Intent = Intent(
        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        "package:${context.packageName}".toUri(),
    )

    fun usageAccessSettingsIntent(): Intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)

    fun systemSettingsIntent(): Intent = Intent(Settings.ACTION_SETTINGS)

    /**
     * Whether Android has the service connected, not just switched on: the switch in Settings
     * stays on after the service crashed and was not restarted, while nothing is blocked.
     * The enabled list only holds services the system is bound to.
     */
    private fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val manager = context.getSystemService<AccessibilityManager>() ?: return false
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any {
                val service = it.resolveInfo.serviceInfo
                service.packageName == context.packageName &&
                    service.name == OpenPauseAccessibilityService::class.java.name
            }
    }

    private fun isUsageAccessGranted(context: Context): Boolean {
        val appOps = context.getSystemService<AppOpsManager>() ?: return false
        val uid = Process.myUid()
        val packageName = context.packageName
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, uid, packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, uid, packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }
}
