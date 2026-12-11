package com.example.android_voice_assistant

import android.content.Context
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Runs inside Shizuku's own process, with shell rights (like `adb shell`).
 * That is what lets Hello Boss switch Wi-Fi, Bluetooth, mobile data, Airplane
 * mode and Location while the phone is locked and the screen is off: no
 * screen, no Quick Settings panel, no unlock.
 *
 * It has no Android UI and no Flutter. The app only ever sends it the fixed
 * commands that DeviceControl.shellCommand() builds.
 */
class ShellService() : IShellService.Stub() {

    // Shizuku looks for this constructor first.
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : this()

    override fun destroy() {
        exitProcess(0)
    }

    override fun run(command: String): String {
        return try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()

            val output = StringBuilder()

            val reader = Thread {
                try {
                    process.inputStream.bufferedReader().forEachLine { line ->
                        if (output.length < 2000) output.append(line).append('\n')
                    }
                } catch (_: Exception) {
                }
            }
            reader.start()

            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                "124\ntimed out"
            } else {
                reader.join(500)
                "${process.exitValue()}\n$output"
            }
        } catch (e: Exception) {
            "1\n${e.message}"
        }
    }
}