package com.jarvis.assistant.device

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.ConsumerIrManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import com.jarvis.assistant.services.JarvisAccessibilityService
import com.jarvis.assistant.services.JarvisNotificationListenerService

enum class OemBackgroundKind(val sectionTitle: String) {
    STANDARD("Background & reliability"),
    XIAOMI("Background & autostart"),
    SAMSUNG("Battery & background apps"),
    ONEPLUS_OPPO("Background & auto-launch"),
    HUAWEI_HONOR("App launch & battery")
}

/**
 * Universal Android device setup, capability detection, and OEM-aware settings navigation.
 * Works cleanly on Google Pixel, Samsung Galaxy, OnePlus, Motorola, Nothing, Sony, Xiaomi, and tablets.
 */
object DeviceSetupHelper {

    fun deviceDisplayName(): String {
        val mfr = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        if (model.isBlank()) return mfr.ifBlank { "Android Device" }
        if (mfr.isBlank() || model.startsWith(mfr, ignoreCase = true)) {
            return model.replaceFirstChar { it.uppercase() }
        }
        return "${mfr.replaceFirstChar { it.uppercase() }} $model"
    }

    fun detectOemBackgroundKind(): OemBackgroundKind {
        val mfr = Build.MANUFACTURER.orEmpty().lowercase()
        val brand = Build.BRAND.orEmpty().lowercase()
        val combined = "$mfr $brand"
        return when {
            combined.contains("xiaomi") || combined.contains("redmi") || combined.contains("poco") ->
                OemBackgroundKind.XIAOMI
            combined.contains("samsung") ->
                OemBackgroundKind.SAMSUNG
            combined.contains("oneplus") || combined.contains("oppo") || combined.contains("realme") || combined.contains("vivo") ->
                OemBackgroundKind.ONEPLUS_OPPO
            combined.contains("huawei") || combined.contains("honor") ->
                OemBackgroundKind.HUAWEI_HONOR
            else -> OemBackgroundKind.STANDARD
        }
    }

    fun hasIrBlaster(context: Context): Boolean = runCatching {
        val ir = context.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
        ir?.hasIrEmitter() == true
    }.getOrDefault(false)

    fun hasFlashlight(context: Context): Boolean = runCatching {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)
    }.getOrDefault(false)

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        if (JarvisAccessibilityService.instance != null) return true
        val expected = ComponentName(context, JarvisAccessibilityService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabled)
        while (splitter.hasNext()) {
            val component = splitter.next()
            if (component.equals(expected, ignoreCase = true)) return true
        }
        return false
    }

    fun isNotificationListenerEnabled(context: Context): Boolean {
        val expected = ComponentName(context, JarvisNotificationListenerService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    fun openAccessibilitySettings(context: Context) {
        launchSafe(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    fun openAppDetailsSettings(context: Context) {
        launchSafe(
            context,
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
            }
        )
    }

    /**
     * Opens the manufacturer-specific background/autostart settings screen when present on the running device,
     * falling back cleanly to standard Android App Details on Pixel / AOSP / other devices.
     */
    fun openOemAutostart(context: Context) {
        val candidates = when (detectOemBackgroundKind()) {
            OemBackgroundKind.XIAOMI -> listOf(
                Intent().setComponent(
                    ComponentName(
                        "com.miui.securitycenter",
                        "com.miui.permcenter.autostart.AutoStartManagementActivity"
                    )
                ),
                Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT)
            )

            OemBackgroundKind.SAMSUNG -> listOf(
                Intent().setComponent(
                    ComponentName(
                        "com.samsung.android.lool",
                        "com.samsung.android.sm.battery.ui.BatteryActivity"
                    )
                ),
                Intent().setComponent(
                    ComponentName(
                        "com.samsung.android.sm",
                        "com.samsung.android.sm.battery.ui.BatteryActivity"
                    )
                )
            )

            OemBackgroundKind.ONEPLUS_OPPO -> listOf(
                Intent().setComponent(
                    ComponentName(
                        "com.oplus.battery",
                        "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"
                    )
                ),
                Intent().setComponent(
                    ComponentName(
                        "com.coloros.safecenter",
                        "com.coloros.safecenter.permission.startup.StartupAppListActivity"
                    )
                ),
                Intent().setComponent(
                    ComponentName(
                        "com.oneplus.security",
                        "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"
                    )
                )
            )

            OemBackgroundKind.HUAWEI_HONOR -> listOf(
                Intent().setComponent(
                    ComponentName(
                        "com.huawei.systemmanager",
                        "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                    )
                )
            )

            OemBackgroundKind.STANDARD -> emptyList()
        }

        for (intent in candidates) {
            if (launchSafe(context, intent, fallbackToAppInfo = false)) return
        }
        openAppDetailsSettings(context)
    }

    /**
     * Opens OEM background pop-up / extra permissions editor where supported,
     * or standard Android "Display over other apps" / App Info on other OEMs.
     */
    fun openOemBackgroundPermissions(context: Context) {
        if (detectOemBackgroundKind() == OemBackgroundKind.XIAOMI) {
            val candidates = listOf(
                Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                    setClassName(
                        "com.miui.securitycenter",
                        "com.miui.permcenter.permissions.PermissionsEditorActivity"
                    )
                    putExtra("extra_pkgname", context.packageName)
                },
                Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                    putExtra("extra_pkgname", context.packageName)
                }
            )
            for (intent in candidates) {
                if (launchSafe(context, intent, fallbackToAppInfo = false)) return
            }
        }
        openOverlaySettings(context)
    }

    fun openBatteryOptimizationSettings(context: Context) {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        if (!launchSafe(context, direct, fallbackToAppInfo = false)) {
            launchSafe(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    fun openDefaultAssistantSettings(context: Context) {
        if (!launchSafe(context, Intent(Settings.ACTION_VOICE_INPUT_SETTINGS), fallbackToAppInfo = false)) {
            launchSafe(context, Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        }
    }

    fun openNotificationListenerSettings(context: Context) {
        launchSafe(context, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    fun openOverlaySettings(context: Context) {
        launchSafe(
            context,
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        )
    }

    fun openWriteSettings(context: Context) {
        launchSafe(
            context,
            Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        )
    }

    fun openDndAccessSettings(context: Context) {
        launchSafe(context, Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
    }

    private fun launchSafe(
        context: Context,
        intent: Intent,
        fallbackToAppInfo: Boolean = true
    ): Boolean {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrElse {
            if (fallbackToAppInfo) {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", context.packageName, null)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                }
            }
            false
        }
    }
}
