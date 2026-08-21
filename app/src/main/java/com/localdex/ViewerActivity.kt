package com.localdex

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.localdex.scrcpy.ScrcpySession
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Fullscreen interactive view of the DeX display.
 *
 * Touch is forwarded to the mirrored display; the system Back gesture/button is
 * forwarded as a DeX Back key. Closing happens through the ✕ button (with
 * confirmation) or the persistent notification's Stop action.
 */
class ViewerActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "ViewerActivity"
    }

    private lateinit var root: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var statusText: TextView
    private lateinit var closeButton: ImageButton
    private lateinit var keyboardButton: ImageButton
    private lateinit var pasteButton: ImageButton
    private lateinit var dexInput: DexInputEditText

    private var surfaceReady = false
    private var surfaceGivenToDecoder = false
    private var screenReceiverRegistered = false
    private var resizeJob: Job? = null

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    Log.i(TAG, "Physical screen off; detaching video Surface")
                    surfaceGivenToDecoder = false
                    session?.videoDecoder?.clearSurface()
                }
                Intent.ACTION_SCREEN_ON -> {
                    Log.i(TAG, "Physical screen on; reattaching video Surface")
                    surfaceGivenToDecoder = false
                    root.postDelayed({ offerSurface() }, 250)
                }
            }
        }
    }

    private val session: ScrcpySession?
        get() = ScrcpySession.current

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val activeSession = session
        if (activeSession == null) {
            finish()
            return
        }

        setContentView(R.layout.activity_viewer)
        root = findViewById(R.id.viewerRoot)
        surfaceView = findViewById(R.id.surfaceView)
        statusText = findViewById(R.id.viewerStatus)
        closeButton = findViewById(R.id.closeButton)
        keyboardButton = findViewById(R.id.keyboardButton)
        pasteButton = findViewById(R.id.pasteButton)
        dexInput = findViewById(R.id.dexInput)

        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)

        ContextCompat.registerReceiver(
            this,
            screenStateReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        screenReceiverRegistered = true

        hideSystemBars()

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                surfaceGivenToDecoder = false
                offerSurface()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                surfaceGivenToDecoder = false
                session?.videoDecoder?.clearSurface()
            }
        })

        surfaceView.setOnTouchListener { view, event ->
            val s = session ?: return@setOnTouchListener false
            s.controller?.forwardMotionEvent(
                event, view.width, view.height, s.videoWidth, s.videoHeight
            )
            true
        }

        makeCloseButtonDraggable()
        configureKeyboardAndClipboard()

        // Fold/unfold and rotation change the container size without recreating the
        // activity (configChanges); keep the surface at the video's aspect ratio.
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) {
                Log.i(TAG, "Phone layout changed: ${or - ol}x${ob - ot} -> ${r - l}x${b - t}")
                val s = session ?: return@addOnLayoutChangeListener
                if (s.videoWidth > 0) applyAspectRatio(s.videoWidth, s.videoHeight)
                scheduleAutoFit(r - l, b - t)
            }
        }

        lifecycleScope.launch {
            activeSession.state.collectLatest { state ->
                when (state) {
                    is ScrcpySession.State.Starting -> statusText.text = state.message
                    is ScrcpySession.State.Running -> {
                        statusText.visibility = View.GONE
                        applyAspectRatio(state.videoWidth, state.videoHeight)
                        offerSurface()
                        scheduleAutoFit(root.width, root.height)
                    }
                    is ScrcpySession.State.Stopped -> {
                        if (state.error != null) {
                            AlertDialog.Builder(this@ViewerActivity)
                                .setTitle("DeX 세션이 종료됐습니다")
                                .setMessage(state.error)
                                .setPositiveButton(R.string.ok) { _, _ -> finish() }
                                .setOnDismissListener { finish() }
                                .show()
                        } else {
                            finish()
                        }
                    }
                }
            }
        }
    }

    /** Hands the surface to the decoder once both exist. Idempotent. */
    private fun offerSurface() {
        if (!surfaceReady || surfaceGivenToDecoder) return
        val decoder = session?.videoDecoder ?: return
        decoder.setSurface(surfaceView.holder.surface)
        surfaceGivenToDecoder = true
    }

    /** Sizes the SurfaceView to exactly the video aspect ratio, centered. */
    private fun applyAspectRatio(videoWidth: Int, videoHeight: Int) {
        if (videoWidth == 0 || videoHeight == 0) return
        root.post {
            val containerWidth = root.width
            val containerHeight = root.height
            if (containerWidth == 0 || containerHeight == 0) return@post

            val scale = minOf(
                containerWidth.toFloat() / videoWidth,
                containerHeight.toFloat() / videoHeight
            )
            val params = surfaceView.layoutParams as FrameLayout.LayoutParams
            params.width = (videoWidth * scale).toInt()
            params.height = (videoHeight * scale).toInt()
            params.gravity = android.view.Gravity.CENTER
            surfaceView.layoutParams = params
        }
    }

    /**
     * Debounces sensor rotation and fold transitions, which may report several
     * intermediate layouts. Resizing the virtual display is enough for scrcpy to
     * renegotiate the stream, so the desktop session and its windows remain alive.
     */
    private fun scheduleAutoFit(containerWidth: Int, containerHeight: Int) {
        if (!Prefs.isAutoFitDisplay(this)) return
        if (containerWidth < 320 || containerHeight < 320) return

        val targetWidth = containerWidth - containerWidth % 2
        val targetHeight = containerHeight - containerHeight % 2
        val activeSession = session ?: return
        // Video metadata may arrive a fraction of a second before the server log
        // exposes the virtual display id. The updated Running state will call us again;
        // waiting here prevents a false "display not ready" error toast at startup.
        if (activeSession.displayId < 0 || activeSession.videoWidth <= 0) return
        if (activeSession.videoWidth == targetWidth && activeSession.videoHeight == targetHeight) {
            return
        }

        resizeJob?.cancel()
        resizeJob = lifecycleScope.launch {
            delay(600)
            if (root.width - root.width % 2 != targetWidth ||
                root.height - root.height % 2 != targetHeight
            ) {
                return@launch
            }

            activeSession.fitDisplayToPhone(targetWidth, targetHeight)
                .onFailure { error ->
                    Toast.makeText(
                        this@ViewerActivity,
                        "DeX 화면을 현재 화면에 맞추지 못했습니다: ${error.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
        }
    }

    /**
     * Tap: stop dialog. Tap-and-hold: drag the button anywhere — it sits where DeX
     * draws its window controls, so it has to be able to get out of the way.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun makeCloseButtonDraggable() {
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startTx = 0f
        var startTy = 0f
        var dragging = false
        val startDrag = Runnable {
            dragging = true
            closeButton.alpha = 0.9f
            closeButton.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        }

        closeButton.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startTx = view.translationX
                    startTy = view.translationY
                    dragging = false
                    view.postDelayed(startDrag, 350)
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (dragging) {
                        view.translationX = startTx + dx
                        view.translationY = startTy + dy
                    } else if (dx * dx + dy * dy > slop * slop) {
                        // Moved before the hold completed: not a tap, not a drag.
                        view.removeCallbacks(startDrag)
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    view.removeCallbacks(startDrag)
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (dragging) {
                        dragging = false
                        view.alpha = 0.5f
                    } else if (dx * dx + dy * dy <= slop * slop) {
                        confirmStop()
                    }
                    true
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    view.removeCallbacks(startDrag)
                    if (dragging) {
                        dragging = false
                        view.alpha = 0.5f
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun confirmStop() {
        val displayId = session?.displayId ?: -1
        val displayNote = if (displayId >= 0) "\n\n가상 화면 ID: $displayId" else ""
        AlertDialog.Builder(this)
            .setTitle("DeX를 종료할까요?")
            .setMessage(
                "세션을 종료하고 가상 화면을 제거합니다. 홈으로 나갔다가 " +
                    "LocalDex 알림으로 다시 돌아올 수도 있습니다.$displayNote"
            )
            .setPositiveButton(R.string.stop_dex) { _, _ ->
                DexService.stop(this)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    @Suppress("DEPRECATION")
    private fun configureKeyboardAndClipboard() {
        dexInput.onCommittedText = { text -> session?.controller?.injectText(text) }
        dexInput.onRemoteKey = { action, keyCode, repeat, metaState ->
            session?.controller?.sendKeyEvent(action, keyCode, repeat, metaState)
        }

        keyboardButton.setOnClickListener {
            val inputMethod = getSystemService(InputMethodManager::class.java)
            if (dexInput.hasFocus()) {
                inputMethod.hideSoftInputFromWindow(dexInput.windowToken, 0)
                dexInput.clearFocus()
                keyboardButton.alpha = 0.5f
            } else {
                dexInput.requestFocus()
                // Wait until WindowManager has acknowledged the new editor focus.
                // SHOW_FORCED is intentional: Fold devices often report a hardware
                // keyboard while mirrored, which otherwise suppresses the soft IME.
                dexInput.postDelayed({
                    inputMethod.showSoftInput(dexInput, InputMethodManager.SHOW_FORCED)
                    WindowInsetsControllerCompat(window, dexInput)
                        .show(WindowInsetsCompat.Type.ime())
                }, 150)
                keyboardButton.alpha = 0.9f
            }
        }

        pasteButton.setOnClickListener {
            val clipboard = getSystemService(ClipboardManager::class.java)
            val text = clipboard.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString()
            if (text.isNullOrEmpty()) {
                Toast.makeText(this, "클립보드에 붙여넣을 텍스트가 없습니다.", Toast.LENGTH_SHORT).show()
            } else {
                session?.controller?.setClipboard(text, paste = true)
                Toast.makeText(this, "DeX에 붙여넣었습니다.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // Physical USB/Bluetooth keys (including keys injected by an outer Mac scrcpy
    // session) go to DeX. Keep phone-level media/power/volume controls local.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val phoneSystemKey = event.keyCode in setOf(
            KeyEvent.KEYCODE_POWER,
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_BRIGHTNESS_UP,
            KeyEvent.KEYCODE_BRIGHTNESS_DOWN,
            KeyEvent.KEYCODE_CAMERA,
        )
        if (!phoneSystemKey && (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)) {
            session?.controller?.sendKeyEvent(
                event.action,
                event.keyCode,
                event.repeatCount,
                event.metaState
            )
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Deprecated in Java")
    @SuppressLint("MissingSuperCall")
    override fun onBackPressed() {
        session?.controller?.sendKeyPress(KeyEvent.KEYCODE_BACK)
    }

    override fun onResume() {
        super.onResume()
        if (!::root.isInitialized) return
        hideSystemBars()
        if (session == null) finish()
        // Samsung may pause the Activity without destroying the SurfaceView when the
        // physical screen dozes. Offer the (now valid) Surface again explicitly so a
        // decoder that was detached in onPause can resume immediately.
        surfaceGivenToDecoder = false
        root.post {
            offerSurface()
            scheduleAutoFit(root.width, root.height)
        }
    }

    override fun onPause() {
        // Do not let MediaCodec keep rendering into a Surface whose display is about
        // to turn off. The DeX/network session stays alive and VideoDecoder buffers
        // the current GOP for a fast resume.
        surfaceGivenToDecoder = false
        session?.videoDecoder?.clearSurface()
        super.onPause()
    }

    override fun onDestroy() {
        resizeJob?.cancel()
        if (screenReceiverRegistered) {
            unregisterReceiver(screenStateReceiver)
            screenReceiverRegistered = false
        }
        super.onDestroy()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}
