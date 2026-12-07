package com.jarvis.assistant.device

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.ConsumerIrManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import com.jarvis.assistant.services.JarvisAccessibilityService
import com.jarvis.assistant.services.JarvisNotificationListenerService

data class HyperIslandCapabilities(
    val supportsAndroidLiveUpdates: Boolean = false,
    val canPostPromotedNotifications: Boolean = false,
    val isXiaomiHyperOs: Boolean = false,
    val hyperOsFocusProtocolVersion: Int = 0,
    val supportsXiaomiHyperIsland: Boolean = false,
    val xiaomiCanShowFocus: Boolean = false
) {
    val isAnyLiveIslandReady: Boolean
        get() = canPostPromotedNotifications || xiaomiCanShowFocus

    val isAnyLiveIslandSupported: Boolean
        get() = supportsAndroidLiveUpdates || supportsXiaomiHyperIsland
}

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

    /**
     * Detects both native Android 16/17 Live Updates (Promoted Ongoing Notifications)
     * and Xiaomi HyperOS 3+ HyperIsland (Focus Protocol v3) availability and grants.
     */
    fun detectHyperIslandCapabilities(context: Context): HyperIslandCapabilities {
        val supportsLiveUpdates = Build.VERSION.SDK_INT >= 36
        val canPostPromoted = if (supportsLiveUpdates) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.canPostPromotedNotifications() == true
            }.getOrDefault(false)
        } else {
            false
        }

        val isXiaomi = detectOemBackgroundKind() == OemBackgroundKind.XIAOMI
        val focusProtocol = if (isXiaomi) {
            runCatching {
                Settings.System.getInt(context.contentResolver, "notification_focus_protocol", 0)
            }.getOrDefault(0)
        } else {
            0
        }

        val dynamicIslandSetting = if (isXiaomi) {
            runCatching {
                Settings.System.getInt(context.contentResolver, "support_dynamic_island", 0) == 1
            }.getOrDefault(false)
        } else {
            false
        }

        val islandPropSupported = if (isXiaomi) readSystemPropertyBoolean("persist.sys.feature.island") else false
        val supportsXiaomiIsland = isXiaomi && (islandPropSupported || dynamicIslandSetting || focusProtocol >= 3)

        val xiaomiFocusGranted = if (supportsXiaomiIsland) {
            queryXiaomiCanShowFocus(context)
        } else {
            false
        }

        return HyperIslandCapabilities(
            supportsAndroidLiveUpdates = supportsLiveUpdates,
            canPostPromotedNotifications = canPostPromoted,
            isXiaomiHyperOs = isXiaomi,
            hyperOsFocusProtocolVersion = focusProtocol,
            supportsXiaomiHyperIsland = supportsXiaomiIsland,
            xiaomiCanShowFocus = xiaomiFocusGranted
        )
    }

    @SuppressLint("PrivateApi")
    private fun readSystemPropertyBoolean(key: String): Boolean = runCatching {
        val spClass = Class.forName("android.os.SystemProperties")
        val getBool = runCatching {
            spClass.getDeclaredMethod("getBoolean", String::class.java, Boolean::class.javaPrimitiveType)
        }.getOrNull()
        if (getBool != null) {
            val res = getBool.invoke(null, key, false) as? Boolean
            if (res == true) return true
        }
        val getStr = spClass.getDeclaredMethod("get", String::class.java, String::class.java)
        val raw = (getStr.invoke(null, key, "") as? String).orEmpty().trim().lowercase()
        raw == "1" || raw == "true"
    }.getOrDefault(false)

    private fun queryXiaomiCanShowFocus(context: Context): Boolean = runCatching {
        val uri = Uri.parse("content://miui.statusbar.notification.public")
        val extras = Bundle().apply { putString("package", context.packageName) }
        val res = context.contentResolver.call(uri, "canShowFocus", null, extras)
        res?.getBoolean("canShowFocus", false) ?: false
    }.getOrDefault(false)

    /**
     * Opens the Android 16/17 Live Updates promotion settings screen (or falls back directly
     * to App Notification Settings where Xiaomi HyperOS displays the HyperIsland toggle).
     */
    fun openLiveUpdatesSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= 36) {
            val promoted = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
            if (launchSafe(context, promoted, fallbackToAppInfo = false)) return
        }
        openAppNotificationSettings(context)
    }

    fun openAppNotificationSettings(context: Context) {
        val notifIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }
        if (!launchSafe(context, notifIntent, fallbackToAppInfo = false)) {
            openAppDetailsSettings(context)
        }
    }

    private const val HOME_LAUNCHER_CACHE_TTL_MS = 300_000L

    @Volatile
    private var cachedHomeLauncherPackages: Set<String> = emptySet()

    @Volatile
    private var cachedHomeLauncherUpdatedAtMs: Long = 0L

    /**
     * Resolves installed Home launcher packages dynamically (excluding Android's internal
     * `com.android.settings` FallbackHome so Settings is never mistaken for the Home screen).
     * Cached in memory for 5 minutes so wake-time `isOnHomeScreen()` checks avoid synchronous
     * `PackageManager` IPC on the main thread (v6.6.0).
     */
    fun getHomeLauncherPackages(context: Context, forceRefresh: Boolean = false): Set<String> {
        val now = System.currentTimeMillis()
        val cached = cachedHomeLauncherPackages
        if (!forceRefresh && cached.isNotEmpty() && (now - cachedHomeLauncherUpdatedAtMs) < HOME_LAUNCHER_CACHE_TTL_MS) {
            return cached
        }
        val resolved = runCatching {
            val pm = context.packageManager
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val found = LinkedHashSet<String>()
            pm.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo
                ?.packageName
                ?.takeIf { it.isNotBlank() && it != "android" && it != "com.android.settings" }
                ?.let { found.add(it) }
            val resolvedList = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    homeIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            }
            for (ri in resolvedList) {
                val pkg = ri.activityInfo?.packageName.orEmpty()
                if (pkg.isNotBlank() && pkg != "android" && pkg != "com.android.settings") {
                    found.add(pkg)
                }
            }
            found.toSet()
        }.getOrDefault(emptySet())
        if (resolved.isNotEmpty()) {
            cachedHomeLauncherPackages = resolved
            cachedHomeLauncherUpdatedAtMs = now
        }
        return resolved.ifEmpty { cached }
    }

    /**
     * Pure JVM home-screen classifier. Returns true only when the screen is unlocked and
     * [foregroundPackage] matches one of the device's real Home launcher packages.
     */
    fun isHomeScreenPackage(
        foregroundPackage: String,
        homeLauncherPackages: Set<String>,
        isKeyguardLocked: Boolean = false
    ): Boolean {
        if (isKeyguardLocked) return false
        val pkg = foregroundPackage.trim()
        if (pkg.isEmpty() || pkg == "com.android.settings") return false
        return pkg in homeLauncherPackages
    }

    /**
     * Live check for whether the user is currently on their Home screen (launcher in foreground,
     * device unlocked). Used to ensure the 3D J.A.R.V.I.S. Ball only appears on the Home screen
     * while HyperIsland handles all in-app summons cleanly.
     */
    fun isOnHomeScreen(context: Context): Boolean {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isKeyguardLocked == true) return false
        val homePackages = getHomeLauncherPackages(context)
        if (homePackages.isEmpty()) return false
        val livePkg = JarvisAccessibilityService.instance?.resolveLiveForegroundPackage()
            ?.takeIf { it.isNotBlank() }
            ?: JarvisAccessibilityService.currentForegroundPackage
        return isHomeScreenPackage(
            foregroundPackage = livePkg,
            homeLauncherPackages = homePackages,
            isKeyguardLocked = false
        )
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
