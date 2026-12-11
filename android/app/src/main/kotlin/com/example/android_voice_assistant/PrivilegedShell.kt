package com.example.android_voice_assistant

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

/**
 * Optional "hands-free mode".
 *
 * Android gives normal apps NO way to change Wi-Fi, Bluetooth, mobile data,
 * Airplane mode or Location directly (setWifiEnabled / BluetoothAdapter.enable
 * are blocked for apps targeting Android 10 / 13+, the rest are system-only).
 * The only thing left is tapping Quick Settings, and Android refuses that on a
 * secured lock screen.
 *
 * Shizuku (a free app, started once through Wireless debugging) lets Hello Boss
 * run shell commands instead, and those work with the phone locked and the
 * screen off. Everything here is best effort: if Shizuku is missing or stops,
 * DeviceControl falls back to the unlock prompt + Quick Settings route.
 *
 * Call everything from the main thread.
 */
object PrivilegedShell {

    enum class Status { NOT_INSTALLED, NOT_RUNNING, NEEDS_PERMISSION, READY }

    data class Result(val ok: Boolean, val output: String)

    private const val TAG = "HelloBossShell"
    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    private const val SHIZUKU_DOWNLOAD = "https://shizuku.rikka.app/download/"
    private const val PERMISSION_REQUEST = 4021

    // Raise this whenever ShellService changes, so Shizuku restarts it.
    private const val SERVICE_VERSION = 1
    private const val BIND_TIMEOUT_MS = 6_000L

    private val main = Handler(Looper.getMainLooper())

    // Commands run one at a time, off the main thread.
    private val worker = Executors.newSingleThreadExecutor()

    private var service: IShellService? = null
    private var binding = false
    private var bindGeneration = 0
    private val waiting = ArrayList<(IShellService?) -> Unit>()

    private var permissionResult: ((Boolean) -> Unit)? = null
    private var listenersAdded = false

    // ---------------------------------------------------------------- status

    fun status(ctx: Context): Status = try {
        when {
            Shizuku.pingBinder() -> when {
                Shizuku.isPreV11() -> Status.NOT_RUNNING
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED ->
                    Status.READY
                else -> Status.NEEDS_PERMISSION
            }
            isInstalled(ctx) -> Status.NOT_RUNNING
            else -> Status.NOT_INSTALLED
        }
    } catch (e: Throwable) {
        Log.w(TAG, "Could not read the Shizuku status", e)
        Status.NOT_RUNNING
    }

    fun isReady(ctx: Context): Boolean = status(ctx) == Status.READY

    private fun isInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    } catch (_: Exception) {
        false
    }

    // ----------------------------------------------------------------- setup

    /**
     * Does the next setup step and says which one it was:
     * "ready", "asked" (Shizuku shows its Allow dialog), "opened_shizuku" or
     * "opened_download".
     */
    fun openSetup(ctx: Context): String = when (status(ctx)) {
        Status.READY -> "ready"

        Status.NEEDS_PERMISSION -> {
            requestPermission { }
            "asked"
        }

        Status.NOT_RUNNING -> {
            val launch = ctx.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            if (launch != null) {
                ctx.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "opened_shizuku"
            } else {
                openDownload(ctx)
            }
        }

        Status.NOT_INSTALLED -> openDownload(ctx)
    }

    private fun openDownload(ctx: Context): String {
        try {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_DOWNLOAD))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not open the Shizuku download page", e)
        }
        return "opened_download"
    }

    fun requestPermission(onResult: (Boolean) -> Unit) {
        try {
            addListeners()

            // The user already chose "Deny and don't ask again". Shizuku's
            // own app (Authorized apps) is the only place to undo that.
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                onResult(false)
                return
            }

            permissionResult = onResult
            Shizuku.requestPermission(PERMISSION_REQUEST)
        } catch (e: Throwable) {
            Log.w(TAG, "Permission request failed", e)
            onResult(false)
        }
    }

    private fun addListeners() {
        if (listenersAdded) return
        listenersAdded = true

        Shizuku.addRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == PERMISSION_REQUEST) {
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                main.post {
                    permissionResult?.invoke(granted)
                    permissionResult = null
                }
            }
        }

        Shizuku.addBinderDeadListener {
            main.post { service = null }
        }
    }

    // ------------------------------------------------------------------- run

    /** Runs a command as the shell user. [onResult] is called on the main thread. */
    fun run(ctx: Context, command: String, onResult: (Result) -> Unit) {
        main.post {
            if (!isReady(ctx)) {
                onResult(Result(false, "Hands-free mode is not ready"))
                return@post
            }

            withService(ctx) { svc ->
                if (svc == null) {
                    onResult(Result(false, "Could not reach Shizuku"))
                    return@withService
                }

                worker.execute {
                    val raw = try {
                        svc.run(command)
                    } catch (e: Throwable) {
                        Log.w(TAG, "Command failed", e)
                        main.post { service = null }
                        "1\n${e.message}"
                    }

                    val code = raw.substringBefore('\n').trim().toIntOrNull() ?: 1
                    val output = raw.substringAfter('\n', "").trim()

                    main.post { onResult(Result(code == 0, output)) }
                }
            }
        }
    }

    private fun withService(ctx: Context, callback: (IShellService?) -> Unit) {
        val current = service

        if (current != null && current.asBinder().pingBinder()) {
            callback(current)
            return
        }

        service = null
        waiting.add(callback)

        if (binding) return
        binding = true
        val generation = ++bindGeneration

        try {
            val args = Shizuku.UserServiceArgs(
                ComponentName(ctx.packageName, ShellService::class.java.name)
            )
                .processNameSuffix("shell")
                .daemon(false)
                .debuggable(false)
                .version(SERVICE_VERSION)

            Shizuku.bindUserService(args, connection)
        } catch (e: Throwable) {
            Log.w(TAG, "Could not bind the shell service", e)
            binding = false
            flush(null)
            return
        }

        main.postDelayed({
            if (binding && generation == bindGeneration) {
                Log.w(TAG, "Timed out waiting for the shell service")
                binding = false
                flush(null)
            }
        }, BIND_TIMEOUT_MS)
    }

    private fun flush(svc: IShellService?) {
        val callbacks = ArrayList(waiting)
        waiting.clear()
        callbacks.forEach { it(svc) }
    }

    private val connection = object : ServiceConnection {

        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            main.post {
                service =
                    if (binder != null && binder.pingBinder()) {
                        IShellService.Stub.asInterface(binder)
                    } else {
                        null
                    }

                binding = false
                flush(service)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            main.post {
                service = null
                binding = false
            }
        }
    }
}