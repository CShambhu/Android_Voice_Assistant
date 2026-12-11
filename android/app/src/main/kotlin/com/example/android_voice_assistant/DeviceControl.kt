package com.example.android_voice_assistant

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Surface
import android.provider.Settings
import android.util.Log

object DeviceControl {

    private const val TAG = "HelloBossControl"

    enum class Feature(
        val display: String,
        val tileLabels: List<String> = emptyList(),
        val dialogLabels: List<String> = emptyList(),
        val fallbackAction: String? = null,
        val tapIcon: Boolean = false,
        val choices: List<String> = emptyList()
    ) {
        FLASHLIGHT("Flashlight"),

        SCREENSHOT("Screenshot"),

        WIFI(
            "Wi-Fi",
            listOf("wi-fi", "wifi", "internet"),
            listOf("wi-fi", "wifi"),
            "android.settings.panel.action.WIFI",
            tapIcon = true
        ),

        BLUETOOTH(
            "Bluetooth",
            listOf("bluetooth"),
            fallbackAction = Settings.ACTION_BLUETOOTH_SETTINGS,
            tapIcon = true
        ),

        LOCATION(
            "Location",
            listOf("location"),
            fallbackAction = Settings.ACTION_LOCATION_SOURCE_SETTINGS
        ),

        AUTO_ROTATE(
            "Auto-rotate",
            listOf("auto-rotate", "auto rotate", "rotation", "portrait"),
            fallbackAction = Settings.ACTION_DISPLAY_SETTINGS
        ),

        AIRPLANE(
            "Airplane mode",
            listOf("airplane", "flight mode", "aeroplane"),
            fallbackAction = Settings.ACTION_AIRPLANE_MODE_SETTINGS,
            tapIcon = true
        ),

        HOTSPOT(
            "Hotspot",
            listOf("hotspot"),
            fallbackAction = Settings.ACTION_WIRELESS_SETTINGS,
            tapIcon = true
        ),

        MOBILE_DATA(
            "Mobile data",
            listOf("mobile data", "internet"),
            listOf("mobile data"),
            "android.settings.panel.action.INTERNET_CONNECTIVITY"
        ),

        QR_SCANNER(
            "QR scanner",
            listOf("scan qr", "qr code", "qr scanner")
        ),

        BATTERY_SAVER(
            "Battery saver",
            listOf("battery saver", "power saving"),
            fallbackAction = Settings.ACTION_BATTERY_SAVER_SETTINGS
        ),

        DND(
            "Do Not Disturb",
            listOf("do not disturb", "dnd"),
            fallbackAction = "android.settings.ZEN_MODE_SETTINGS",
            tapIcon = true,
            // The dialog that appears: pick "Until I turn it off".
            choices = listOf(
                "until i turn it off",
                "until you turn it off",
                "until you turn this off",
                "until turned off"
            )
        ),

        SCREEN_RECORD(
            "Screen recorder",
            listOf("screen record")
        ),

        NFC(
            "NFC",
            listOf("nfc"),
            fallbackAction = "android.settings.panel.action.NFC"
        ),

        DARK_MODE(
            "Dark mode",
            listOf("dark theme", "dark mode"),
            fallbackAction = Settings.ACTION_DISPLAY_SETTINGS
        ),

        CAST(
            "Cast",
            listOf("screen cast", "cast", "smart view"),
            fallbackAction = Settings.ACTION_CAST_SETTINGS
        ),

        QUICK_SHARE(
            "Quick Share",
            listOf("quick share", "nearby share")
        ),

        DATA_SAVER(
            "Data saver",
            listOf("data saver", "data saving"),
            fallbackAction = "android.settings.DATA_USAGE_SETTINGS"
        )
    }

    private var torchOn = false
    private var torchRegistered = false

    private val ui = Handler(Looper.getMainLooper())

    // =========================================================================
    // ENTRY POINT
    //
    // Order of attack, best first:
    //   1. Direct Android APIs (flashlight, Do Not Disturb, auto-rotate).
    //      Work with the phone locked and the screen off.
    //   2. Already in the requested state? Say so, touch nothing.
    //   3. Hands-free mode (Shizuku, optional): Wi-Fi, Bluetooth, mobile data,
    //      Airplane mode, Location ... switched by a shell command. Works with
    //      the phone locked and the screen off. No screen, no unlock.
    //   4. Fallback: locked phone -> Android's own unlock prompt, then the
    //      Quick Settings tile. Unlocked phone -> the tile straight away.
    //
    // Hello Boss never sees or stores the PIN / pattern / fingerprint.
    // =========================================================================

    fun execute(
        ctx: Context,
        feature: Feature,
        desired: Boolean?,
        report: (String) -> Unit
    ) {
        val app = ctx.applicationContext
        Log.i(TAG, "EXECUTE ${feature.display} desired=$desired")

        // 1. Direct APIs ------------------------------------------------------
        when (feature) {
            Feature.FLASHLIGHT -> {
                report(
                    try {
                        flashlight(app, desired)
                    } catch (e: Exception) {
                        "Could not use the flashlight: ${e.message}"
                    }
                )
                return
            }

            Feature.DND -> {
                val nm = app.getSystemService(NotificationManager::class.java)
                if (nm.isNotificationPolicyAccessGranted) {
                    report(
                        try {
                            doNotDisturb(nm, desired)
                        } catch (e: Exception) {
                            "Could not change Do Not Disturb: ${e.message}"
                        }
                    )
                    return
                }
            }

            Feature.AUTO_ROTATE -> {
                if (Settings.System.canWrite(app)) {
                    report(
                        try {
                            autoRotate(app, desired)
                        } catch (e: Exception) {
                            "Could not change auto-rotate: ${e.message}"
                        }
                    )
                    return
                }
            }

            else -> Unit
        }

        // 2. Already done? -----------------------------------------------------
        val before = realState(app, feature)
        val target: Boolean? = desired ?: before?.let { !it }

        if (desired != null && before != null && before == desired) {
            report("${feature.display} is already ${onOff(desired)}")
            return
        }

        // 3. Hands-free mode ---------------------------------------------------
        if (target != null && trySecureSettings(app, feature, target)) {
            awaitState(app, feature, target) { actual ->
                report(resultText(feature, target, actual))
            }
            return
        }

        val command = if (target != null) shellCommand(feature, target) else null

        if (command != null && PrivilegedShell.isReady(app)) {
            PrivilegedShell.run(app, command) { result ->
                if (!result.ok) {
                    Log.w(TAG, "Shell command failed: ${result.output}")
                    fallback(app, feature, desired, report)
                    return@run
                }

                awaitState(app, feature, target!!) { actual ->
                    report(resultText(feature, target, actual))
                }
            }
            return
        }

        if (target == null && shellCommand(feature, true) != null &&
            PrivilegedShell.isReady(app)
        ) {
            // Hands-free mode is ready, but this phone will not tell us the
            // current state, so "toggle" would be a guess.
            report("Say \"turn ${feature.display} on\" or \"off\"")
            return
        }

        // 4. Fallback ----------------------------------------------------------
        fallback(app, feature, desired, report)
    }

    private fun onOff(on: Boolean) = if (on) "on" else "off"

    private fun resultText(feature: Feature, target: Boolean, actual: Boolean?): String =
        when {
            actual == null -> "${feature.display} ${onOff(target)}"
            actual == target -> "${feature.display} turned ${onOff(target)}"
            else -> "Tried to turn ${feature.display} ${onOff(target)}, " +
                "but it is still ${onOff(actual)}."
        }

    // Waits (up to ~4 s) for the real setting to reach [target]. Wi-Fi and
    // Bluetooth take a moment, so the first read is often still "old".
    private fun awaitState(
        ctx: Context,
        feature: Feature,
        target: Boolean,
        done: (Boolean?) -> Unit
    ) {
        var tries = 0

        val poll = object : Runnable {
            override fun run() {
                val actual = realState(ctx, feature)
                tries++

                if (actual == null || actual == target || tries >= 13) {
                    done(actual)
                } else {
                    ui.postDelayed(this, 300)
                }
            }
        }

        ui.postDelayed(poll, 250)
    }

    // ---------------------------------------------------------------- fallback

    private fun fallback(
        ctx: Context,
        feature: Feature,
        desired: Boolean?,
        report: (String) -> Unit
    ) {
        val keyguard = ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

        // Locked: Android ignores Quick Settings taps behind a secure lock
        // screen, so ask the user to unlock with Android's own prompt and
        // run the command right after.
        if (keyguard.isKeyguardLocked) {
            if (feature == Feature.AUTO_ROTATE) {
                report(
                    "Unlock your phone to change auto-rotate. To change it " +
                        "with the screen off, allow \"Modify system settings\" " +
                        "for Hello Boss."
                )
                return
            }

            requestUnlock(ctx, feature, desired, report)
            return
        }

        withScreenOn(ctx, true) {
            when (feature) {
                Feature.SCREENSHOT -> {
                    val service = VoiceAccessibilityService.instance

                    when {
                        service == null -> report("Turn on Accessibility first")
                        service.captureScreenshot() -> report("Screenshot taken")
                        else -> report("Could not take a screenshot")
                    }
                }

                Feature.AIRPLANE -> airplaneMode(ctx, desired, report)

                else -> tile(ctx, feature, desired, report)
            }
        }
    }

    private fun requestUnlock(
        ctx: Context,
        feature: Feature,
        desired: Boolean?,
        report: (String) -> Unit
    ) {
        val word = desired?.let { onOff(it) } ?: "toggled"

        try {
            ctx.startActivity(
                Intent(ctx, UnlockActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(UnlockActivity.EXTRA_FEATURE, feature.name)
                    .putExtra(UnlockActivity.EXTRA_DESIRED, desired?.toString() ?: "")
            )

            report("Unlock your phone to turn ${feature.display} $word")
        } catch (e: Exception) {
            Log.e(TAG, "Could not show the unlock prompt", e)
            report("${feature.display} needs the phone unlocked first")
        }
    }

    // ------------------------------------------------------- hands-free mode

    /** Features a shell command can switch (see PrivilegedShell). */
    fun supportsHandsFree(feature: Feature): Boolean = shellCommand(feature, true) != null

    // One FIXED command per feature. No user text ever goes into these.
    private fun shellCommand(feature: Feature, on: Boolean): String? {
        val enable = if (on) "enable" else "disable"
        val one = if (on) 1 else 0

        return when (feature) {
            Feature.WIFI -> "svc wifi $enable"
            Feature.BLUETOOTH -> "svc bluetooth $enable"
            Feature.MOBILE_DATA -> "svc data $enable"

            Feature.AIRPLANE ->
                "cmd connectivity airplane-mode $enable || " +
                    "{ settings put global airplane_mode_on $one; " +
                    "am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $on; }"

            Feature.LOCATION ->
                "cmd location set-location-enabled $on || " +
                    "settings put secure location_mode ${if (on) 3 else 0}"

            Feature.AUTO_ROTATE ->
                if (on) "settings put system accelerometer_rotation 1"
                else "settings put system accelerometer_rotation 0; " +
                    "settings put system user_rotation 0"

            Feature.DND ->
                "cmd notification set_dnd ${if (on) "priority" else "off"}"

            Feature.NFC -> "svc nfc $enable"
            Feature.DARK_MODE -> "cmd uimode night ${if (on) "yes" else "no"}"
            Feature.BATTERY_SAVER -> "settings put global low_power $one"
            Feature.DATA_SAVER -> "cmd netpolicy set restrict-background $on"

            else -> null
        }
    }

    // Location can also be switched without Shizuku, if the developer/user
    // granted WRITE_SECURE_SETTINGS once over ADB:
    //   adb shell pm grant com.example.android_voice_assistant android.permission.WRITE_SECURE_SETTINGS
    @Suppress("DEPRECATION")
    private fun trySecureSettings(ctx: Context, feature: Feature, on: Boolean): Boolean {
        if (feature != Feature.LOCATION) return false

        if (ctx.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") !=
            PackageManager.PERMISSION_GRANTED
        ) return false

        return try {
            Settings.Secure.putInt(
                ctx.contentResolver,
                Settings.Secure.LOCATION_MODE,
                if (on) Settings.Secure.LOCATION_MODE_HIGH_ACCURACY
                else Settings.Secure.LOCATION_MODE_OFF
            )
        } catch (e: Exception) {
            Log.w(TAG, "Secure settings write failed", e)
            false
        }
    }

    // ------------------------------------------------------------- real state

    /**
     * What the phone is ACTUALLY doing, or null when we cannot tell.
     * Only features with a reliable reading are listed; for the rest we trust
     * the command's result.
     */
    @Suppress("DEPRECATION")
    fun realState(ctx: Context, feature: Feature): Boolean? = try {
        when (feature) {
            Feature.WIFI -> {
                val wifi = ctx.applicationContext
                    .getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifi.isWifiEnabled
            }

            Feature.BLUETOOTH -> {
                val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                val adapter = manager.adapter
                // "Turning on" counts as on, so we do not report a false failure.
                adapter?.let { it.state == android.bluetooth.BluetoothAdapter.STATE_ON ||
                    it.state == android.bluetooth.BluetoothAdapter.STATE_TURNING_ON }
            }

            Feature.LOCATION -> {
                val manager = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                manager.isLocationEnabled
            }

            Feature.AIRPLANE -> isAirplaneOn(ctx)

            Feature.AUTO_ROTATE ->
                Settings.System.getInt(
                    ctx.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0
                ) == 1

            Feature.DND ->
                ctx.getSystemService(NotificationManager::class.java)
                    .currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL

            Feature.BATTERY_SAVER ->
                (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode

            Feature.MOBILE_DATA -> {
                // Readable on most phones; -1 (missing) means "unknown".
                val v = Settings.Global.getInt(ctx.contentResolver, "mobile_data", -1)
                if (v == -1) null else v == 1
            }

            else -> null
        }
    } catch (e: Exception) {
        Log.w(TAG, "Could not read ${feature.display} state", e)
        null
    }

    // Wakes the screen if it is off, then runs the action.
    // This does NOT unlock a PIN/pattern/fingerprint lock.
    @Suppress("DEPRECATION")
private fun withScreenOn(
    ctx: Context,
    needed: Boolean,
    action: () -> Unit
) {
    val pm = ctx.getSystemService(
        Context.POWER_SERVICE
    ) as PowerManager

    if (!needed || pm.isInteractive) {
        action()
        return
    }

    try {
        val wakeLock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
            "HelloBoss:WakeScreen"
        )

        wakeLock.acquire(5_000)

        Handler(Looper.getMainLooper()).postDelayed({
            try {
                if (wakeLock.isHeld) {
                    wakeLock.release()
                }
            } catch (_: Exception) {
            }

            action()
        }, 1000)

    } catch (e: Exception) {
        Log.e(TAG, "Could not wake screen", e)
        action()
    }
}

    // ----------------------------------------
    // AIRPLANE MODE (no shell access)
    // ----------------------------------------
    //
    // There is no public API to toggle it. Without hands-free mode: tap the
    // Flight mode tile through Accessibility, else open Android's own page.
    // The REAL resulting state is always what gets reported.

    private fun isAirplaneOn(ctx: Context): Boolean =
        Settings.Global.getInt(
            ctx.contentResolver,
            Settings.Global.AIRPLANE_MODE_ON,
            0
        ) == 1

    private fun airplaneMode(
        ctx: Context,
        desired: Boolean?,
        report: (String) -> Unit
    ) {
        val now = isAirplaneOn(ctx)
        val target = desired ?: !now
        val word = onOff(target)

        if (now == target) {
            report("Airplane mode is already $word")
            return
        }

        val tileService = VoiceAccessibilityService.instance

        if (tileService != null) {
            tileService.toggleQuickSettingTile(
                labels = Feature.AIRPLANE.tileLabels,
                desired = target,
                dialogLabels = Feature.AIRPLANE.dialogLabels,
                tapIcon = Feature.AIRPLANE.tapIcon,
                choices = Feature.AIRPLANE.choices,
                openBySwipe = false,
                probe = { isAirplaneOn(ctx) }
            ) { result ->
                if (result == TileResult.NOT_FOUND) {
                    airplaneViaPage(ctx, target, report)
                } else {
                    awaitState(ctx, Feature.AIRPLANE, target) { actual ->
                        report(resultText(Feature.AIRPLANE, target, actual))
                    }
                }
            }
            return
        }

        airplaneViaPage(ctx, target, report)
    }

    // Fallback when there is no Flight mode tile: Airplane mode page.
    private fun airplaneViaPage(
        ctx: Context,
        target: Boolean,
        report: (String) -> Unit
    ) {
        val word = if (target) "on" else "off"

        // Open Android's own Airplane mode page.
        try {
            ctx.startActivity(
                Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Log.e(TAG, "Could not open Airplane mode settings", e)
            report("Airplane mode settings could not be opened.")
            return
        }

        val service = VoiceAccessibilityService.instance

        if (service == null) {
            watchAirplaneMode(ctx, target)
            report(
                "Turn on Hello Boss in Accessibility for one-step switching. " +
                    "For now, tap the switch to turn Airplane mode $word."
            )
            return
        }

        // Tap the switch on that page for the user, then leave the page.
        service.toggleSwitchOnScreen(
            labels = listOf("airplane", "flight", "aeroplane"),
            desired = target
        ) { _ ->
            Handler(Looper.getMainLooper()).postDelayed({
                val actual = isAirplaneOn(ctx)

                if (actual == target) {
                    service.goBack()
                    report("Airplane mode $word")
                } else {
                    watchAirplaneMode(ctx, target)
                    report(
                        "I could not tap the switch. Tap it yourself to " +
                            "turn Airplane mode $word."
                    )
                }
            }, 1200)
        }
    }

    // Waits (up to 60 s) for the real setting to change, then says so.
    private fun watchAirplaneMode(ctx: Context, target: Boolean) {
        val appCtx = ctx.applicationContext
        val handler = Handler(Looper.getMainLooper())
        var done = false

        lateinit var observer: ContentObserver

        fun stop() {
            if (done) return
            done = true
            try {
                appCtx.contentResolver.unregisterContentObserver(observer)
            } catch (_: Exception) {
            }
        }

        observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                val on = isAirplaneOn(appCtx)

                if (on == target) {
                    MainActivity.emitServiceEvent(
                        "status",
                        if (on) "Airplane mode is now ON"
                        else "Airplane mode is now OFF"
                    )
                    stop()
                }
            }
        }

        appCtx.contentResolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.AIRPLANE_MODE_ON),
            false,
            observer
        )

        handler.postDelayed({
            if (!done) {
                MainActivity.emitServiceEvent(
                    "status",
                    "Airplane mode did not change " +
                        "(still ${if (isAirplaneOn(appCtx)) "ON" else "OFF"})"
                )
                stop()
            }
        }, 60_000)
    }

    // ----------------------------------------
    // FLASHLIGHT
    // ----------------------------------------

    private fun flashlight(ctx: Context, desired: Boolean?): String {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager

        val id = cm.cameraIdList.firstOrNull {
            val characteristics = cm.getCameraCharacteristics(it)

            characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                characteristics.get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: return "This phone has no flashlight"

        if (!torchRegistered) {
            cm.registerTorchCallback(
                object : CameraManager.TorchCallback() {
                    override fun onTorchModeChanged(
                        cameraId: String,
                        enabled: Boolean
                    ) {
                        if (cameraId == id) {
                            torchOn = enabled
                        }
                    }
                },
                Handler(Looper.getMainLooper())
            )

            torchRegistered = true
        }

        val target = desired ?: !torchOn

        return try {
            cm.setTorchMode(id, target)
            torchOn = target

            if (target) "Flashlight on" else "Flashlight off"
        } catch (e: Exception) {
            "Could not use the flashlight: ${e.message}"
        }
    }

    // ----------------------------------------
    // AUTO ROTATE (needs "Modify system settings")
    // ----------------------------------------

    private fun autoRotate(ctx: Context, desired: Boolean?): String {
        val cr = ctx.contentResolver

        val current =
            Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0) == 1

        val target = desired ?: !current

        Settings.System.putInt(
            cr,
            Settings.System.ACCELEROMETER_ROTATION,
            if (target) 1 else 0
        )

        // Off = locked upright (portrait), like the Quick Settings tile.
        if (!target) {
            Settings.System.putInt(cr, Settings.System.USER_ROTATION, Surface.ROTATION_0)
        }

        return "Auto-rotate ${onOff(target)}"
    }

    // ----------------------------------------
    // DO NOT DISTURB
    // ----------------------------------------

    private fun doNotDisturb(nm: NotificationManager, desired: Boolean?): String {
        val current =
            nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL

        val target = desired ?: !current

        if (current == target) {
            return if (target) {
                "Do Not Disturb is already ON"
            } else {
                "Do Not Disturb is already OFF"
            }
        }

        nm.setInterruptionFilter(
            if (target) {
                NotificationManager.INTERRUPTION_FILTER_PRIORITY
            } else {
                NotificationManager.INTERRUPTION_FILTER_ALL
            }
        )

        val actual =
            nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL

        return if (actual == target) {
            if (target) "Do Not Disturb turned ON" else "Do Not Disturb turned OFF"
        } else {
            "Android did not change Do Not Disturb"
        }
    }

    // ----------------------------------------
    // QUICK SETTINGS TILE CONTROL (fallback)
    // ----------------------------------------

    private fun tile(
        ctx: Context,
        feature: Feature,
        desired: Boolean?,
        report: (String) -> Unit
    ) {
        val service = VoiceAccessibilityService.instance

        if (service == null) {
            report("Turn on Accessibility first")
            return
        }

        val before = realState(ctx, feature)
        val target: Boolean? = desired ?: before?.let { !it }
        val word = desired?.let { onOff(it) } ?: "toggled"

        service.toggleQuickSettingTile(
            labels = feature.tileLabels,
            desired = desired,
            dialogLabels = feature.dialogLabels,
            tapIcon = feature.tapIcon,
            choices = feature.choices,
            openBySwipe = false,
            probe = if (before != null) { { realState(ctx, feature) } } else null
        ) { result ->

            Log.i(TAG, "Tile result for ${feature.display}: $result")

            when (result) {
                TileResult.CHANGED,
                TileResult.FAILED -> {
                    // Trust the phone, not the tile's description.
                    if (target != null && before != null) {
                        awaitState(ctx, feature, target) { actual ->
                            report(resultText(feature, target, actual))
                        }
                    } else if (result == TileResult.CHANGED) {
                        report("${feature.display} $word")
                    } else {
                        report(
                            "Tried to turn ${feature.display} $word, but could " +
                                "not verify the change."
                        )
                    }
                }

                TileResult.ALREADY -> report("${feature.display} is already $word")

                TileResult.NOT_FOUND -> {
                    openFallback(ctx, feature)

                    report(
                        "Could not find the ${feature.display} tile in Quick " +
                            "Settings. Add it to your panel. Opened settings instead."
                    )
                }
            }
        }
    }

    // ----------------------------------------
    // FALLBACK SETTINGS
    // ----------------------------------------

    private fun openFallback(ctx: Context, feature: Feature) {
        val action = feature.fallbackAction ?: return

        try {
            Log.e(TAG, "Opening fallback settings: $action")

            ctx.startActivity(
                Intent(action).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "Could not open fallback settings", e)
        }
    }
}