package com.localdex.scrcpy

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.localdex.Adb
import com.localdex.Prefs
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * One DeX session: starts scrcpy-server on the device (over the device's own wireless
 * debugging), which creates a virtual display, and owns the video/control sockets
 * until stopped.
 *
 * A virtual display shows no preview window on the main screen (unlike an overlay
 * display) and touches no global display settings. On Android 16 QPR2+ / One UI 8.5+
 * such displays default to fullscreen windowing (scrcpy issue #6143), so once the
 * display id is known the session forces it to freeform with
 * `wm set-display-windowing-mode` — giving movable, resizable windows.
 */
class ScrcpySession(
    private val context: Context,
    private val displaySpec: String,
) {
    sealed class State {
        data class Starting(val message: String) : State()
        data class Running(val videoWidth: Int, val videoHeight: Int, val displayId: Int) : State()
        data class Stopped(val error: String?) : State()
    }

    companion object {
        private const val TAG = "ScrcpySession"

        private const val SERVER_ASSET = "scrcpy-server"
        private const val SERVER_VERSION = "4.1"

        private const val CONNECT_RETRIES = 40
        private const val CONNECT_RETRY_DELAY_MS = 250L
        private const val SESSION_SCREEN_TIMEOUT_MS = 600_000L

        /** The one live session, owned by DexService. */
        @Volatile
        var current: ScrcpySession? = null
    }

    private val _state = MutableStateFlow<State>(State.Starting("ADB 연결 중…"))
    val state: StateFlow<State> = _state

    // Survives cancellation of callers: stop() must always run to completion so
    // nothing (server process, streams) leaks past the session.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val stopped = AtomicBoolean(false)
    private val resizeMutex = Mutex()

    private var manager: AbsAdbConnectionManager? = null
    private var shellStream: AdbStream? = null
    private var videoStream: AdbStream? = null
    private var controlStream: AdbStream? = null
    private var audioStream: AdbStream? = null
    private var previousFreeformSupport: String? = null
    private var previousScreenTimeout: String? = null
    private var previousShowImeWithHardKeyboard: String? = null

    var videoDecoder: VideoDecoder? = null
        private set
    var controller: Controller? = null
        private set
    var audioPlayer: AudioPlayer? = null
        private set

    @Volatile
    var videoWidth = 0
        private set

    @Volatile
    var videoHeight = 0
        private set

    /** The Android display id of the virtual display, for `scrcpy --display-id=N`. */
    @Volatile
    var displayId = -1
        private set

    /** Tail of the server's stdout/stderr, kept for error reporting. */
    private val serverLog = StringBuilder()

    private val displayIdPattern = Regex("New display: .*\\(id=(\\d+)\\)")

    fun start() {
        scope.launch {
            try {
                runSession()
            } catch (e: Exception) {
                Log.e(TAG, "Session failed", e)
                stop(errorForUser(e))
            }
        }
    }

    private suspend fun runSession() {
        val startedAt = SystemClock.elapsedRealtime()
        val manager = Adb.createManager(context)
        this.manager = manager

        if (!manager.autoConnect(context, 10_000)) {
            throw IOException("ADB에 연결하지 못했습니다. 무선 디버깅이 켜져 있고 페어링됐는지 확인하세요.")
        }
        Log.i(TAG, "ADB connected in ${SystemClock.elapsedRealtime() - startedAt} ms")

        setStarting("DeX 화면 준비 중…")
        // Read into memory (~700 KB): AssetFileDescriptor can't report the size of a
        // compressed asset, and pushFile needs the exact byte count for `head -c`.
        val serverBytes = context.assets.open(SERVER_ASSET).use { it.readBytes() }
        val serverHash = MessageDigest.getInstance("SHA-256")
            .digest(serverBytes)
            .joinToString("") { "%02x".format(it) }
        val serverRemotePath = "/data/local/tmp/localdex-scrcpy-${serverHash.take(16)}.jar"
        val cached = Adb.runShell(
            manager,
            "if [ -f $serverRemotePath ]; then echo LOCALDEX_CACHE_HIT; fi"
        ).contains("LOCALDEX_CACHE_HIT")
        if (cached) {
            Log.i(TAG, "Using cached scrcpy server: $serverRemotePath")
        } else {
            setStarting("DeX 서버 파일 준비 중…")
            Adb.pushFile(
                manager,
                serverBytes.inputStream(),
                serverBytes.size.toLong(),
                serverRemotePath
            )
            Log.i(TAG, "Cached scrcpy server: $serverRemotePath")
        }

        // Recover a value left behind if Android killed the previous app process before
        // stop() could run. This prevents LocalDex from permanently changing a global
        // developer option after an update, crash, or force-stop.
        Prefs.getPendingFreeformRestore(context)?.let { pendingValue ->
            restoreFreeformSetting(manager, pendingValue)
            Prefs.clearPendingFreeformRestore(context)
            Log.i(TAG, "Recovered stale freeform setting: $pendingValue")
        }

        Prefs.getPendingScreenTimeoutRestore(context)?.let { pendingValue ->
            restoreScreenTimeout(manager, pendingValue)
            Prefs.clearPendingScreenTimeoutRestore(context)
            Log.i(TAG, "Recovered stale screen timeout: $pendingValue")
        }
        Prefs.getPendingImeRestore(context)?.let { pendingValue ->
            restoreShowImeSetting(manager, pendingValue)
            Prefs.clearPendingImeRestore(context)
            Log.i(TAG, "Recovered stale hardware-keyboard IME setting: $pendingValue")
        }

        try {
            previousScreenTimeout = Adb.runShell(
                manager, "settings get system screen_off_timeout"
            ).trim().takeIf { it.toLongOrNull() != null }
            previousScreenTimeout?.let {
                Prefs.setPendingScreenTimeoutRestore(context, it)
                Adb.runShell(
                    manager,
                    "settings put system screen_off_timeout $SESSION_SCREEN_TIMEOUT_MS"
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not apply the temporary screen timeout", e)
        }

        try {
            previousShowImeWithHardKeyboard = Adb.runShell(
                manager, "settings get secure show_ime_with_hard_keyboard"
            ).trim()
            Prefs.setPendingImeRestore(
                context,
                previousShowImeWithHardKeyboard ?: "null"
            )
            Adb.runShell(manager, "settings put secure show_ime_with_hard_keyboard 1")
        } catch (e: Exception) {
            Log.w(TAG, "Could not enable the temporary on-screen keyboard setting", e)
        }

        // "Enable freeform windows" (a standard developer option). Without it, apps on
        // the DeX display open full screen with no window controls. Takes effect for
        // newly started apps; some builds want a reboot.
        try {
            previousFreeformSupport = Adb.runShell(
                manager, "settings get global enable_freeform_support"
            ).trim()
            Prefs.setPendingFreeformRestore(context, previousFreeformSupport ?: "null")
            Adb.runShell(manager, "settings put global enable_freeform_support 1")
        } catch (e: Exception) {
            Log.w(TAG, "Could not enable freeform windows", e)
        }

        val scid = Random.nextInt(1, Int.MAX_VALUE)
        val scidHex = String.format("%08x", scid)
        val command = "CLASSPATH=$serverRemotePath app_process / com.genymobile.scrcpy.Server " +
            "$SERVER_VERSION scid=$scidHex log_level=info " +
            "video=true audio=true audio_codec=raw control=true video_codec=h264 cleanup=false " +
            "tunnel_forward=true send_device_meta=false send_dummy_byte=false " +
            "new_display=$displaySpec"

        val shell = manager.openStream("shell:$command")
        shellStream = shell
        checkNotStopped(shell)
        startServerLogReader(shell)

        setStarting("DeX 화면 열기 중…")
        val socketName = "localabstract:scrcpy_$scidHex"
        val video = connectWithRetry(manager, socketName)
        videoStream = video
        checkNotStopped(video)
        val audio = connectWithRetry(manager, socketName, retries = 8)
        audioStream = audio
        checkNotStopped(audio)
        val control = connectWithRetry(manager, socketName, retries = 8)
        controlStream = control
        checkNotStopped(control)

        val decoder = VideoDecoder(
            input = video.openInputStream(),
            onVideoSize = { w, h ->
                videoWidth = w
                videoHeight = h
                _state.value = State.Running(w, h, displayId)
            },
            onError = { message -> stop(message) },
        )
        videoDecoder = decoder
        decoder.start()

        val player = AudioPlayer(
            input = audio.openInputStream(),
            onUnavailable = { reason -> Log.w(TAG, "Audio unavailable: $reason") },
        )
        audioPlayer = player
        player.start()

        val ctrl = Controller(
            control.openOutputStream(),
            control.openInputStream(),
            onClipboard = { text ->
                Handler(Looper.getMainLooper()).post {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    val currentText = clipboard.primaryClip
                        ?.getItemAt(0)?.coerceToText(context)?.toString()
                    if (currentText != text) {
                        clipboard.setPrimaryClip(ClipData.newPlainText("DeX", text))
                    }
                }
            }
        )
        controller = ctrl
        ctrl.start()

        setStarting("DeX 화면 열기 중…")
    }

    /**
     * If stop() ran while a stream was being opened, its cleanup may have missed the
     * stream that was just assigned — close it here and bail out of startup.
     */
    private fun checkNotStopped(stream: AdbStream) {
        if (stopped.get()) {
            try {
                stream.close()
            } catch (e: Exception) {
                // Best effort.
            }
            throw CancellationException("시작 중 DeX 세션이 종료됐습니다.")
        }
    }

    private fun setStarting(message: String) {
        if (_state.value !is State.Stopped) {
            _state.value = State.Starting(message)
        }
    }

    private suspend fun connectWithRetry(
        manager: AbsAdbConnectionManager,
        socketName: String,
        retries: Int = CONNECT_RETRIES,
    ): AdbStream {
        var lastError: Exception? = null
        repeat(retries) {
            try {
                val stream = withTimeoutOrNull(3000L) {
                    runInterruptible { manager.openStream(socketName) }
                }
                if (stream != null) return stream
            } catch (e: Exception) {
                lastError = e
            }
            delay(CONNECT_RETRY_DELAY_MS)
        }
        throw IOException(
            "DeX 화면이 시작되지 않았습니다. 서버 로그:\n${serverLogTail()}",
            lastError
        )
    }

    private fun startServerLogReader(shell: AdbStream) {
        Thread({
            try {
                val input = shell.openInputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    val text = String(buffer, 0, read)
                    synchronized(serverLog) {
                        serverLog.append(text)
                        if (serverLog.length > 8192) serverLog.delete(0, serverLog.length - 8192)
                    }
                    parseDisplayId(text)
                    Log.i(TAG, "[server] ${text.trim()}")
                }
            } catch (e: IOException) {
                // Stream closed on stop; done.
            }
        }, "localdex-server-log").start()
    }

    private fun parseDisplayId(logChunk: String) {
        if (displayId != -1) return
        val id = displayIdPattern.find(logChunk)?.groupValues?.get(1)?.toIntOrNull() ?: return
        displayId = id
        Log.i(TAG, "Virtual display id: $id")

        // Freeform is not activated on app-created virtual displays on this Android
        // generation, but the per-display windowing mode (checked before all desktop
        // mode heuristics in DisplayWindowSettings.getWindowingModeLocked) can simply
        // be forced. Mode 5 = WINDOWING_MODE_FREEFORM.
        scope.launch {
            try {
                val manager = this@ScrcpySession.manager ?: return@launch
                Adb.runShell(manager, "wm set-display-windowing-mode -d $id 5")
                val check = Adb.runShell(manager, "wm get-display-windowing-mode -d $id")
                Log.i(TAG, "Windowing mode after force: $check")
            } catch (e: Exception) {
                Log.w(TAG, "Could not force freeform on display $id", e)
            }
        }

        // If video is already running, re-emit so observers pick up the id.
        val current = _state.value
        if (current is State.Running) {
            _state.value = current.copy(displayId = id)
        }
    }

    private fun serverLogTail(): String = synchronized(serverLog) {
        serverLog.toString().trim().takeLast(500).ifEmpty { "(출력 없음)" }
    }

    private fun errorForUser(e: Exception): String {
        return e.message ?: e.javaClass.simpleName
    }

    /**
     * Fits the live virtual display without restarting scrcpy. Samsung's secondary
     * launcher must keep a landscape base size; portrait is produced by rotating that
     * display, not by creating a portrait desktop (which renders black on One UI 8.5).
     * scrcpy emits a new video-session packet and [VideoDecoder] reconfigures itself.
     */
    suspend fun fitDisplayToPhone(width: Int, height: Int): Result<Unit> = runCatching {
        val evenWidth = (width - width % 2).coerceIn(320, 4096)
        val evenHeight = (height - height % 2).coerceIn(320, 4096)
        val landscapeWidth = maxOf(evenWidth, evenHeight)
        val landscapeHeight = minOf(evenWidth, evenHeight)
        val rotation = if (evenHeight > evenWidth) 1 else 0

        resizeMutex.withLock {
            if (stopped.get()) throw IOException("DeX 세션이 종료됐습니다.")
            if (videoWidth == evenWidth && videoHeight == evenHeight) return@withLock

            val id = displayId
            if (id < 0) throw IOException("가상 화면이 아직 준비되지 않았습니다.")
            val adb = manager ?: throw IOException("ADB가 연결되지 않았습니다.")

            Adb.runShell(
                adb,
                "wm size ${landscapeWidth}x${landscapeHeight} -d $id && " +
                    "wm user-rotation -d $id lock $rotation"
            )
            Log.i(
                TAG,
                "Requested display fit: base=${landscapeWidth}x$landscapeHeight " +
                    "rotation=$rotation target=${evenWidth}x$evenHeight (id=$id)"
            )
        }
    }

    /** Idempotent; safe from any thread. Tears everything down, then reports [error]. */
    fun stop(error: String? = null) {
        if (!stopped.compareAndSet(false, true)) return

        scope.launch {
            videoDecoder?.stop()
            audioPlayer?.stop()
            controller?.stop()

            listOf(videoStream, audioStream, controlStream, shellStream).forEach { stream ->
                try {
                    stream?.close()
                } catch (e: Exception) {
                    // Best effort.
                }
            }

            try {
                manager?.let { adb ->
                    restoreFreeformSetting(adb, previousFreeformSupport)
                    Prefs.clearPendingFreeformRestore(context)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not restore freeform setting", e)
            }

            try {
                manager?.let { adb ->
                    restoreScreenTimeout(adb, previousScreenTimeout)
                    Prefs.clearPendingScreenTimeoutRestore(context)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not restore screen timeout", e)
            }
            try {
                manager?.let { adb ->
                    restoreShowImeSetting(adb, previousShowImeWithHardKeyboard)
                    Prefs.clearPendingImeRestore(context)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not restore hardware-keyboard IME setting", e)
            }

            try {
                manager?.close()
            } catch (e: Exception) {
                // Best effort.
            }

            _state.value = State.Stopped(error)
            if (current === this@ScrcpySession) current = null
            scope.cancel()
        }
    }

    private suspend fun restoreFreeformSetting(
        adb: AbsAdbConnectionManager,
        previousValue: String?
    ) {
        when (previousValue) {
            "0", "1" -> Adb.runShell(
                adb,
                "settings put global enable_freeform_support $previousValue"
            )
            else -> Adb.runShell(adb, "settings delete global enable_freeform_support")
        }
    }

    private suspend fun restoreScreenTimeout(
        adb: AbsAdbConnectionManager,
        previousValue: String?
    ) {
        val timeout = previousValue?.toLongOrNull() ?: return
        Adb.runShell(adb, "settings put system screen_off_timeout $timeout")
    }

    private suspend fun restoreShowImeSetting(
        adb: AbsAdbConnectionManager,
        previousValue: String?
    ) {
        when (previousValue) {
            "0", "1" -> Adb.runShell(
                adb,
                "settings put secure show_ime_with_hard_keyboard $previousValue"
            )
            else -> Adb.runShell(adb, "settings delete secure show_ime_with_hard_keyboard")
        }
    }
}
