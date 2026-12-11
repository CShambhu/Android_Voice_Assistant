package com.example.android_voice_assistant

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.voxrt.sdk.wakeword.VoxrtWakeWordEngine
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class WakeWordService : Service() {

    companion object {
        const val ACTION_START = "hello.boss.START"
        const val ACTION_STOP = "hello.boss.STOP"
        const val ACTION_LANGUAGE = "hello.boss.LANGUAGE"

        // MIC TOGGLE: the notification button sends this.
        const val ACTION_MIC_TOGGLE = "hello.boss.MIC_TOGGLE"
        private const val PREF_MIC_ON = "mic_on"
        const val EXTRA_LANGUAGE = "language"

        private const val CHANNEL_ID = "hello_boss_listener"
        private const val NOTIFICATION_ID = 4101
        private const val TAG = "WakeWordService"

        // Wake-word strictness (0..1). 0.90 is the SDK's tested default:
        // ~0.5% false triggers, ~98% of real "Hey Assistant" caught.
        // Lower (0.85) hears you more easily but triggers on noise more;
        // higher (0.95) is stricter but misses ~1 in 4 real wake words.
        private const val WAKE_THRESHOLD = 0.90f

        // The CPU wake lock is taken with a timeout and renewed while the
        // service runs, so a stuck service can never hold it forever.
        private const val CPU_LOCK_TIMEOUT_MS = 10 * 60 * 1000L
        private const val CPU_LOCK_RENEW_MS = 9 * 60 * 1000L

        // Partial app-name matches need at least this many letters, so a
        // short label such as "X" can't match unrelated app names.
        private const val MIN_PARTIAL_MATCH_LENGTH = 3

        /** True while the listener is really running (read by the UI). */
        @Volatile
        var isActive: Boolean = false
            private set

        /** MIC TOGGLE: false while the user has paused the microphone. */
        @Volatile
        var micEnabled: Boolean = true
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    // Keeps the CPU running while the screen is off, so the wake-word
    // listener (and its capture thread) isn't put to sleep by Android.
    private var cpuLock: PowerManager.WakeLock? = null

    // Re-arms the timed lock every few minutes while listening continues.
    private val renewCpuLock = object : Runnable {
        override fun run() {
            if (!running.get()) return

            try {
                cpuLock?.acquire(CPU_LOCK_TIMEOUT_MS)
            } catch (e: Exception) {
                Log.e(TAG, "Could not renew the CPU lock", e)
            }

            mainHandler.postDelayed(this, CPU_LOCK_RENEW_MS)
        }
    }

    private fun holdCpu() {
        try {
            if (cpuLock == null) {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                cpuLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "HelloBoss:listening"
                ).apply { setReferenceCounted(false) }
            }

            cpuLock?.acquire(CPU_LOCK_TIMEOUT_MS)

            mainHandler.removeCallbacks(renewCpuLock)
            mainHandler.postDelayed(renewCpuLock, CPU_LOCK_RENEW_MS)
        } catch (e: Exception) {
            Log.e(TAG, "Could not hold the CPU awake", e)
        }
    }

    private fun releaseCpu() {
        mainHandler.removeCallbacks(renewCpuLock)

        try {
            if (cpuLock?.isHeld == true) cpuLock?.release()
        } catch (_: Exception) {
        }
        cpuLock = null
    }
    private val running = AtomicBoolean(false)
    private val capturing = AtomicBoolean(false)

    @Volatile
    private var recorder: AudioRecord? = null

    @Volatile
    private var captureThread: Thread? = null

    private var speechRecognizer: SpeechRecognizer? = null
    private var language = "en-US"
    private var restarting = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        // Restore the chosen language if the service was restarted.
        language = getSharedPreferences("hello_boss_prefs", MODE_PRIVATE)
            .getString("language", "en-US") ?: "en-US"

        // MIC TOGGLE: remember the switch, also across restarts.
        micEnabled = getSharedPreferences("hello_boss_prefs", MODE_PRIVATE)
            .getBoolean(PREF_MIC_ON, true)
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        when (intent?.action ?: ACTION_START) {
            ACTION_START -> {
                // MIC TOGGLE: starting from the app means "microphone on",
                // even if it was paused from the notification earlier.
                // (intent == null is Android restarting the service, which
                // keeps the saved choice.)
                if (intent != null && !micEnabled) {
                    if (running.get()) {
                        setMicrophone(true)
                    } else {
                        micEnabled = true
                        getSharedPreferences("hello_boss_prefs", MODE_PRIVATE)
                            .edit()
                            .putBoolean(PREF_MIC_ON, true)
                            .apply()
                    }
                }

                startListeningService()
            }

            ACTION_STOP -> stopListeningService()

            ACTION_MIC_TOGGLE -> setMicrophone(!micEnabled)

            ACTION_LANGUAGE -> {
                language = intent?.getStringExtra(EXTRA_LANGUAGE) ?: "en-US"

                getSharedPreferences("hello_boss_prefs", MODE_PRIVATE)
                    .edit()
                    .putString("language", language)
                    .apply()

                if (running.get() && !capturing.get()) {
                    startWakeCapture()
                }
            }
        }

        // STICKY: if Android kills the process (e.g. when the app is cleared
        // from Recents on some phones), ask it to restart the listener.
        return START_STICKY
    }




      private fun startListeningService() {
        if (!running.compareAndSet(false, true)) return

        if (
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            running.set(false)
            isActive = false
            report("status", "stopped")
            report("error", "Microphone permission has not been granted")
            stopSelf()
            return
        }

        try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification()
            )

            isActive = micEnabled

            if (micEnabled) {
                holdCpu()
                report("status", "listening")
                startWakeCapture()
            } else {
                report("mic", "off")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not start foreground service", e)
            running.set(false)
            isActive = false
            report("status", "stopped")
            report("error", "Service startup failed: ${e.message}")
            stopSelf()
        }
    }


    private fun startWakeCapture() {
        if (!running.get() || !micEnabled) return

        if (!capturing.compareAndSet(false, true)) return

        var engine: VoxrtWakeWordEngine? = null
        var audio: AudioRecord? = null

        try {
            engine = VoxrtWakeWordEngine.fromAssetBytes(
                assets,
                "voxrt_wake_word.vxrt"
            )

                        engine.setThreshold(WAKE_THRESHOLD)
engine.setCooldownFrames(100)

            val sampleRate = 16000
            val blockSamples = 1600

            val minBuffer = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )

            check(minBuffer > 0) {
                "AudioRecord buffer configuration failed: $minBuffer"
            }

            audio = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, blockSamples * 4)
            )

            check(audio.state == AudioRecord.STATE_INITIALIZED) {
                "AudioRecord could not initialize"
            }

            recorder = audio

            val activeAudio = audio
            val activeEngine = engine

            captureThread = Thread({
                var detected = false
                val buffer = ShortArray(blockSamples)

                try {
                    activeAudio.startRecording()

                    while (running.get() && capturing.get()) {
                        val count = activeAudio.read(
                            buffer,
                            0,
                            buffer.size,
                            AudioRecord.READ_BLOCKING
                        )

                        if (count < 0) {
                            Log.e(TAG, "AudioRecord.read failed: $count")
                            break
                        }

                        if (count == 0) continue

                        val chunk = if (count == buffer.size) {
                            buffer
                        } else {
                            buffer.copyOf(count)
                        }

                        val detections = activeEngine.processPcm(chunk)

                        if (detections.isNotEmpty()) {
                            Log.i(TAG, "Wake word detected: $detections")
                            detected = true
                            capturing.set(false)
                            break
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Wake capture failed", e)

                    mainHandler.post {
                        report(
                            "error",
                            "Wake capture failed: ${e.message}"
                        )
                    }
                } finally {
                    try {
                        if (
                            activeAudio.recordingState ==
                            AudioRecord.RECORDSTATE_RECORDING
                        ) {
                            activeAudio.stop()
                        }
                    } catch (_: Exception) {
                    }

                    try {
                        activeAudio.release()
                    } catch (_: Exception) {
                    }

                    try {
                        activeEngine.close()
                    } catch (_: Exception) {
                    }

                    recorder = null
                    captureThread = null
                    capturing.set(false)

                    if (detected && running.get() && micEnabled) {
                        mainHandler.post {
                            beginCommandRecognition()
                        }
                    } else if (running.get() && micEnabled) {
                        mainHandler.postDelayed({
                            if (
                                running.get() &&
                                !capturing.get() &&
                                !restarting
                            ) {
                                startWakeCapture()
                            }
                        }, 500)
                    }
                }
            }, "VoxRT-WakeCapture")

            captureThread?.start()

        } catch (e: Exception) {
            Log.e(TAG, "Could not start VoxRT", e)

            try {
                audio?.release()
            } catch (_: Exception) {
            }

            try {
                engine?.close()
            } catch (_: Exception) {
            }

            recorder = null
            captureThread = null
            capturing.set(false)

            report("error", "Could not start VoxRT: ${e.message}")
        }
    }

    private fun beginCommandRecognition() {
        if (!running.get() || restarting) return

        restarting = true

        report("wakeWord", "Hey Assistant")
        report("status", "command")

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            report("error", "Android speech recognition is unavailable")
            finishCommandPhase()
            return
        }

        try {
            speechRecognizer?.destroy()

            speechRecognizer =
                SpeechRecognizer.createSpeechRecognizer(this)

            speechRecognizer?.setRecognitionListener(
                object : RecognitionListener {

                    override fun onReadyForSpeech(
                        params: android.os.Bundle?
                    ) = Unit

                    override fun onBeginningOfSpeech() = Unit

                    override fun onRmsChanged(rmsdB: Float) = Unit

                    override fun onBufferReceived(buffer: ByteArray?) = Unit

                    override fun onEndOfSpeech() = Unit

                    
override fun onError(error: Int) {
    val message = when (error) {
        SpeechRecognizer.ERROR_AUDIO ->
            "Audio recording error"

        SpeechRecognizer.ERROR_CLIENT ->
            "Speech recognizer client error"

        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "Microphone permission missing"

        SpeechRecognizer.ERROR_NO_MATCH ->
            "No speech matched"

        SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
            "No speech heard in time"

        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
            "Recognizer is busy"

        SpeechRecognizer.ERROR_NETWORK ->
            "Network error"

        SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "Network timeout"

        SpeechRecognizer.ERROR_SERVER ->
            "Recognition server error"

        else -> "Speech recognition error code: $error"
    }

    Log.e(TAG, message)
    report("error", message)
    finishCommandPhase()
}


                    override fun onResults(
    results: android.os.Bundle?
) {
    val alternatives = results
        ?.getStringArrayList(
            SpeechRecognizer.RESULTS_RECOGNITION
        )
        .orEmpty()

    Log.i(TAG, "Recognition alternatives: $alternatives")

    val spoken = alternatives.firstOrNull().orEmpty().trim()

    if (spoken.isNotEmpty()) {
        Log.i(TAG, "Recognized command: $spoken")
        report("command", spoken)
        handleCommand(spoken)
    } else {
        Log.w(TAG, "Speech recognizer returned no command")
        report("error", "No command was recognized")
    }

    finishCommandPhase()
}

                    override fun onPartialResults(
                        partialResults: android.os.Bundle?
                    ) = Unit

                    override fun onEvent(
                        eventType: Int,
                        params: android.os.Bundle?
                    ) = Unit
                }
            )

            val request = Intent(
                RecognizerIntent.ACTION_RECOGNIZE_SPEECH
            ).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE,
                    language
                )
                putExtra(
                    RecognizerIntent.EXTRA_PARTIAL_RESULTS,
                    false
                )
                // Use the on-device model when the language pack is installed
                // (private and works without internet). Android falls back to
                // its online service when the pack is missing.
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }

            speechRecognizer?.startListening(request)

        } catch (e: Exception) {
            Log.e(TAG, "Command recognition failed", e)
            report("error", "Recognition failed: ${e.message}")
            finishCommandPhase()
        }
    }

    private fun handleCommand(spoken: String) {
        val command = spoken.trim().trimEnd('.', '!', '?')
        val normalizedCommand = normalize(command)
        // Phone controls (Wi-Fi, flashlight, screenshot, ...). Checked first so that
// "start screen recording" isn't treated as "open an app called ...".
val handledAsControl = ControlCommandParser.handle(applicationContext, spoken) { message ->
    report("status", message)
}
if (handledAsControl) return

        // Stop the Hello Boss listening service.
        if (
            Regex(
                """^(?:(?:hey|hello)\s+(?:boss|assistant)\s+)?(?:please\s+)?(?:close|quit|exit|stop)\s+(?:this app|hello boss|the assistant|listening)(?:\s+service)?$""",
                RegexOption.IGNORE_CASE
            ).matches(command)
        ) {
            report("status", "Stopping Hello Boss")
            stopListeningService()
            return
        }

        // Return to the Android home screen.
        if (
            Regex(
                """^(?:(?:hey|hello)\s+(?:boss|assistant)\s+)?(?:please\s+)?(?:go\s+)?(?:to\s+)?home(?:\s+screen)?$""",
                RegexOption.IGNORE_CASE
            ).matches(command)
        ) {
            goHome()
            return
        }

        // Open Android's app switcher through Accessibility, if supported.
        if (
            Regex(
                """^(?:(?:hey|hello)\s+(?:boss|assistant)\s+)?(?:please\s+)?(?:open|show)\s+(?:recent apps|app switcher)$""",
                RegexOption.IGNORE_CASE
            ).matches(command)
        ) {
            report(
                "error",
                "Opening Recents requires an enabled Accessibility Service."
            )
            return
        }

        // Close/exit commands for other apps.
        val closeMatch = Regex(
            """^(?:(?:hey|hello)\s+(?:boss|assistant)\s+)?(?:please\s+)?(?:close|quit|exit|leave)\s+(.+?)$""",
            RegexOption.IGNORE_CASE
        ).find(command)

        if (closeMatch != null) {
            val requested = closeMatch.groupValues[1]
                .trim()
                .removePrefix("the ")
                .trim()

            if (normalize(requested) in setOf(
                    "thisapp",
                    "helloboss",
                    "theassistant"
                )
            ) {
                report("status", "Stopping Hello Boss")
                stopListeningService()
                return
            }

            closeRequestedApp(requested)
            return
        }

        // Open/launch commands.
        val openMatch = Regex(
            """^(?:(?:hey|hello)\s+(?:boss|assistant)\s+)?(?:please\s+)?(?:open|launch|start|run)\s+(.+?)$""",
            RegexOption.IGNORE_CASE
        ).find(command)

        if (openMatch != null) {
            openRequestedApp(openMatch.groupValues[1].trim())
            return
        }

        report("error", "Command not recognized: $spoken")
    }

    
private fun closeRequestedApp(requested: String) {
    // Only apps the user selected can be closed; this reports its own
    // errors (nothing selected / not selected / not found / ambiguous).
    val target = resolveSelectedApp(requested, "close") ?: return

    val label = target.first
    val pkg = target.second

     val accessibility = VoiceAccessibilityService.instance
    val front = accessibility?.foregroundPackage

    Log.i(
        TAG,
        "Close $label ($pkg): front=$front, accessibility=${accessibility != null}"
    )

    // Android only lets us end an app that is NOT on screen. If the app is
    // in front (or we can't tell which app is), go Home first, then close it.
    val maybeInFront = front == null || front == pkg

    if (accessibility != null && maybeInFront) {
        if (!accessibility.goHome()) {
            report("error", "Could not leave $label to close it")
            return
        }

        mainHandler.postDelayed({ killApp(label, pkg) }, 1200)
        return
    }

    killApp(
        label,
        pkg,
        if (accessibility == null) {
            ". If it was on screen, turn on Hello Boss Voice Controls in Accessibility settings."
        } else {
            ""
        }
    )
}

private fun killApp(label: String, pkg: String, note: String = "") {
    try {
        val manager = getSystemService(ActivityManager::class.java)
        manager.killBackgroundProcesses(pkg)
        Log.i(TAG, "killBackgroundProcesses($pkg) called")
        report("status", "Closed $label$note")
    } catch (e: Exception) {
        Log.e(TAG, "Could not close $label", e)
        report("error", "Could not close $label: ${e.message}")
    }
}

/**
 * Finds the ONE installed app the user asked for, but only among the apps
 * they selected. Returns null (after reporting why) otherwise.
 */
private fun resolveSelectedApp(
    requested: String,
    verb: String
): Triple<String, String, Intent>? {
    val requestedName = normalize(requested)

    if (requestedName.isBlank()) {
        report("error", "Please say an app name")
        return null
    }

    val allowed = AllowedApps.load(this)

    if (allowed.isEmpty()) {
        report(
            "error",
            "No apps are selected. Choose the apps Hello Boss may control first."
        )
        return null
    }

    return try {
        val pm = packageManager

        val candidates = pm.getInstalledApplications(
            PackageManager.GET_META_DATA
        ).mapNotNull { app ->
            val launchIntent =
                pm.getLaunchIntentForPackage(app.packageName)
                    ?: return@mapNotNull null

            Triple(
                pm.getApplicationLabel(app).toString(),
                app.packageName,
                launchIntent
            )
        }

        val matches = findMatches(
            candidates.filter { it.second in allowed },
            requestedName
        )

        when {
            matches.size == 1 -> matches.first()

            matches.size > 1 -> {
                report(
                    "error",
                    "Multiple apps match '$requested'. Say the full app name."
                )
                null
            }

            findMatches(candidates, requestedName).isNotEmpty() -> {
                report(
                    "error",
                    "$requested is not in your selected apps, so Hello Boss won't $verb it."
                )
                null
            }

            else -> {
                report("error", "No app matched: $requested")
                null
            }
        }
    } catch (e: Exception) {
        Log.e(TAG, "Could not look up $requested", e)
        report("error", "Could not look up $requested: ${e.message}")
        null
    }
}

    
private fun goHome() {
    val accessibility = VoiceAccessibilityService.instance

    if (accessibility == null) {
        report(
            "error",
            "Enable Hello Boss Voice Controls in Android Accessibility settings first."
        )

        try {
            startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "Could not open Accessibility settings", e)
        }

        return
    }

    if (accessibility.goHome()) {
        report("status", "Home screen opened")
    } else {
        report("error", "Android could not perform the Home action")
    }
}


    private fun openRequestedApp(requested: String) {
        val requestedName = normalize(requested)

        if (requestedName.isBlank()) {
            report("error", "Please say an app name")
            return
        }

                val allowed = AllowedApps.load(this)

        if (allowed.isEmpty()) {
            report(
                "error",
                "No apps are selected. Choose the apps Hello Boss may control first."
            )
            return
        }
        
        try {
            val pm = packageManager

            val candidates = pm.getInstalledApplications(
                PackageManager.GET_META_DATA
            ).mapNotNull { app ->
                val launchIntent =
                    pm.getLaunchIntentForPackage(app.packageName)
                        ?: return@mapNotNull null

                val label = pm.getApplicationLabel(app).toString()

                Triple(label, app.packageName, launchIntent)
            }

                        // Hello Boss may only control the apps the user selected.
            val allowedCandidates = candidates.filter {
                it.second in allowed
            }

            val matches = findMatches(allowedCandidates, requestedName)

            if (matches.isEmpty() &&
                findMatches(candidates, requestedName).isNotEmpty()
            ) {
                report(
                    "error",
                    "$requested is not in your selected apps, so Hello Boss won't open it."
                )
                return
            }

            when (matches.size) {
                0 -> {
                    report(
                        "error",
                        "No launchable app matched: $requested"
                    )
                }

                                1 -> {
                    val selected = matches.first()

                    if (launchApp(selected.first, selected.third)) {
                        report("launched", selected.first)
                        report("status", "Opened ${selected.first}")
                    }
                }

                else -> {
                    report(
                        "error",
                        "Multiple apps match '$requested'. Say the full app name."
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not open app", e)
            report("error", "Could not open app: ${e.message}")
        }
    }

        /**
     * Starts [intent] even when another app is currently in the foreground.
     *
     * Android 10+ silently drops startActivity() calls from an app that has
     * no visible window (a foreground service does not count). Hello Boss
     * only has a visible window for the very first command, which is why the
     * 2nd/3rd app never opened. Apps holding "Display over other apps"
     * (SYSTEM_ALERT_WINDOW) are exempt, so we require it and tell the user
     * how to grant it instead of failing silently.
     */
    private fun launchApp(label: String, intent: Intent): Boolean {
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        )

        val canStartFromBackground =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                Settings.canDrawOverlays(this)

        if (!canStartFromBackground) {
            // The launch may still work if Hello Boss happens to be visible,
            // so try it, but make the missing permission obvious.
            Log.w(TAG, "Overlay permission missing; background launch may be blocked")
            report(
                "error",
                "Allow \"Display over other apps\" for Hello Boss so it can " +
                    "open $label while another app is open."
            )

            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:$packageName")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) {
                Log.e(TAG, "Could not open overlay permission settings", e)
            }

            return false
        }

        return try {
            // Prefer the accessibility service's context when it is enabled:
            // it is bound by the system and is the most reliable launcher.
            val launcher: android.content.Context =
                VoiceAccessibilityService.instance ?: this

            launcher.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Could not launch $label", e)
            report("error", "Could not open $label: ${e.message}")
            false
        }
    }

        /** Exact label match first, then partial match, within [pool]. */
    private fun findMatches(
        pool: List<Triple<String, String, Intent>>,
        requestedName: String
    ): List<Triple<String, String, Intent>> {
        val exact = pool.filter { normalize(it.first) == requestedName }
        if (exact.isNotEmpty()) return exact

        return pool.filter {
            val appName = normalize(it.first)

            // A label with no a-z/0-9 characters (e.g. Nepali) normalizes
            // to "" and would otherwise partially match every request.
            // Very short names (e.g. "X") only ever match exactly, otherwise
            // "close Xender" could close the wrong app.
            appName.length >= MIN_PARTIAL_MATCH_LENGTH &&
                requestedName.length >= MIN_PARTIAL_MATCH_LENGTH &&
                (appName.contains(requestedName) ||
                    requestedName.contains(appName))
        }
    }

    private fun normalize(value: String): String {
        return value.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]"), "")
    }

    private fun finishCommandPhase() {
    // Ignore duplicate callbacks from the same recognition session.
    if (!restarting) return

    restarting = false

    val recognizer = speechRecognizer
    speechRecognizer = null

    try {
        recognizer?.cancel()
    } catch (e: Exception) {
        Log.w(TAG, "Could not cancel recognizer", e)
    }

    try {
        recognizer?.destroy()
    } catch (e: Exception) {
        Log.w(TAG, "Could not destroy recognizer", e)
    }

    if (!running.get()) return

        // Delay "listening" so the result of the command (Opened / Closed /
    // error message) stays visible instead of being replaced instantly.
    mainHandler.postDelayed({
        if (running.get() && micEnabled) report("status", "listening")
    }, 3000)

    mainHandler.postDelayed({
        if (!running.get()) return@postDelayed

        // Do not start another capture while one is active.
        if (capturing.get()) return@postDelayed

        Log.i(TAG, "Restarting wake-word capture")
        startWakeCapture()
    }, 1000)
}

    // MIC TOGGLE ------------------------------------------------------------
    // Off = the microphone is released completely (no wake-word listening, no
    // command recognition). The service and its notification stay, so the same
    // button can switch it back on.
    private fun setMicrophone(on: Boolean) {
        if (!running.get()) return
        if (on == micEnabled) return

        micEnabled = on

        getSharedPreferences("hello_boss_prefs", MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_MIC_ON, on)
            .apply()

        // The app reads this to show the right button.
        isActive = on

        if (on) {
            holdCpu()
            report("mic", "on")
            report("status", "listening")
            startWakeCapture()
        } else {
            // Ends the capture loop; it releases the AudioRecord itself.
            capturing.set(false)

            try {
                speechRecognizer?.cancel()
                speechRecognizer?.destroy()
            } catch (_: Exception) {
            }
            speechRecognizer = null
            restarting = false

            releaseCpu()
            report("mic", "off")
        }

        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    private fun stopListeningService() {
                isActive = false
        running.set(false)
        capturing.set(false)

        mainHandler.removeCallbacksAndMessages(null)

        try {
            recorder?.stop()
        } catch (_: Exception) {
        }

        speechRecognizer?.cancel()
        speechRecognizer?.destroy()
        speechRecognizer = null

        restarting = false

        stopForeground(STOP_FOREGROUND_REMOVE)
        report("status", "stopped")
        stopSelf()
    }

    private fun buildNotification(): Notification {
        // MIC TOGGLE: tapping the notification itself switches the microphone.
        val toggleIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, WakeWordService::class.java)
                .setAction(ACTION_MIC_TOGGLE),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        val on = micEnabled

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(applicationInfo.icon)
            .setContentTitle(
                if (on) "Hello Boss is listening" else "Hello Boss microphone is off"
            )
            .setContentText(
                if (on) "Click to turn off microphone"
                else "Click to turn on microphone"
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(toggleIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Wake-word listening",
                NotificationManager.IMPORTANCE_LOW
            )

            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    private fun report(type: String, value: String) {
        MainActivity.emitServiceEvent(type, value)
    }

    override fun onDestroy() {
        releaseCpu()
        isActive = false
        running.set(false)
        capturing.set(false)

        mainHandler.removeCallbacksAndMessages(null)

        try {
            recorder?.stop()
        } catch (_: Exception) {
        }

        speechRecognizer?.cancel()
        speechRecognizer?.destroy()
        speechRecognizer = null

        try {
            recorder?.release()
        } catch (_: Exception) {
        }

        recorder = null

        super.onDestroy()
    }
}