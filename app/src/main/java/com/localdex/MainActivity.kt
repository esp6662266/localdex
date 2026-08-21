package com.localdex

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.localdex.scrcpy.ScrcpySession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { checkStatus(forceCheck = true) }

    private lateinit var statusText: TextView
    private lateinit var actionButton: Button
    private lateinit var refreshButton: Button
    private lateinit var configGroup: View
    private lateinit var autoFitDisplay: CheckBox
    private lateinit var displaySpecField: EditText
    private lateinit var startButton: Button
    private lateinit var viewerButton: Button
    private lateinit var stopButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        actionButton = findViewById(R.id.actionButton)
        refreshButton = findViewById(R.id.refreshButton)
        configGroup = findViewById(R.id.configGroup)
        autoFitDisplay = findViewById(R.id.autoFitDisplay)
        displaySpecField = findViewById(R.id.displaySpecField)
        startButton = findViewById(R.id.startButton)
        viewerButton = findViewById(R.id.viewerButton)
        stopButton = findViewById(R.id.stopButton)

        displaySpecField.setText(Prefs.getDisplaySpec(this))
        autoFitDisplay.isChecked = Prefs.isAutoFitDisplay(this)
        autoFitDisplay.setOnCheckedChangeListener { _, enabled ->
            Prefs.setAutoFitDisplay(this, enabled)
            updateAutoFitDisplaySpec()
        }
        updateAutoFitDisplaySpec()

        refreshButton.setOnClickListener { checkStatus(forceCheck = true) }
        startButton.setOnClickListener { startDex() }
        viewerButton.setOnClickListener {
            startActivity(Intent(this, ViewerActivity::class.java))
        }
        stopButton.setOnClickListener {
            DexService.stop(this)
            statusText.postDelayed({ checkStatus() }, 500)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        val fromPairing = intent?.getBooleanExtra(EXTRA_FROM_PAIRING, false) == true
        if (fromPairing) {
            intent.removeExtra(EXTRA_FROM_PAIRING)
        }
        checkStatus(forceCheck = fromPairing)
    }

    private fun checkStatus(forceCheck: Boolean = false) {
        if (ScrcpySession.current != null) {
            showRunningState()
            return
        }

        lifecycleScope.launch {
            val status = withContext(Dispatchers.IO) {
                Adb.getConnectionStatus(this@MainActivity, forceCheck)
            }

            when (status) {
                Adb.ConnectionStatus.CONNECTED -> {
                    showConnectedState()
                    stopService(Intent(this@MainActivity, PairingInputService::class.java))
                    Prefs.setHasPairedBefore(this@MainActivity)
                }
                else -> showSetupChecklist()
            }
        }
    }

    private fun showRunningState() {
        val displayId = ScrcpySession.current?.displayId ?: -1
        statusText.text = if (displayId >= 0) {
            "🖥️ DeX가 실행 중입니다. (화면 $displayId)\n\n" +
                "같은 ADB 연결의 컴퓨터에서도 열 수 있습니다:\n\n" +
                "scrcpy --display-id=$displayId"
        } else {
            // The display id arrives from the server log moments after start.
            statusText.postDelayed({ if (ScrcpySession.current != null) checkStatus() }, 1000)
            "🖥️ DeX 세션 시작 중…"
        }
        actionButton.visibility = View.GONE
        refreshButton.visibility = View.GONE
        configGroup.visibility = View.GONE
        startButton.visibility = View.GONE
        viewerButton.visibility = View.VISIBLE
        stopButton.visibility = View.VISIBLE
    }

    private fun showConnectedState() {
        updateAutoFitDisplaySpec()
        statusText.text = "✅ ADB가 연결됐습니다.\n\n" + if (autoFitDisplay.isChecked) {
            "회전·접기·펼침 상태에 맞춰 DeX 화면이 자동으로 변경됩니다."
        } else {
            "화면 설정은 WIDTHxHEIGHT/DPI 형식입니다. DPI가 낮으면 공간이 " +
                "넓어지고, 높으면 글자와 아이콘이 커집니다."
        }
        actionButton.visibility = View.GONE
        refreshButton.visibility = View.VISIBLE
        configGroup.visibility = View.VISIBLE
        startButton.visibility = View.VISIBLE
        viewerButton.visibility = View.GONE
        stopButton.visibility = View.GONE
    }

    private fun showSetupChecklist() {
        val devModeEnabled = isDeveloperOptionsEnabled()
        val notificationsEnabled = NotificationManagerCompat.from(this).areNotificationsEnabled()

        val step1 = if (devModeEnabled) "✅" else "⬜"
        val step2 = if (notificationsEnabled) "✅" else "⬜"
        val step3 = if (devModeEnabled && notificationsEnabled) "⬜" else "⚪"

        statusText.text = buildString {
            append("설정 진행 상태:\n\n")
            append("$step1 1단계: 개발자 옵션 켜기\n")
            if (!devModeEnabled) {
                append("   • 설정 → 휴대전화 정보 → 소프트웨어 정보\n")
                append("   • 빌드번호를 7번 누르세요.\n\n")
            } else {
                append("   완료!\n\n")
            }
            append("$step2 2단계: 알림 허용\n")
            if (!notificationsEnabled) {
                append("   • 페어링 코드 입력에 필요합니다.\n\n")
            } else {
                append("   완료!\n\n")
            }
            append("$step3 3단계: 무선 ADB 페어링\n")
            if (devModeEnabled && notificationsEnabled) {
                append("   • 아래의 '페어링 시작'을 누르세요.\n")
                append("   • 무선 디버깅에서 '페어링 코드로 기기 페어링'을 누르세요.\n")
                append("   • LocalDex 알림에 6자리 코드를 입력하세요.\n")
            } else {
                append("   이전 단계를 먼저 완료하세요.\n")
            }
        }

        when {
            !devModeEnabled -> {
                actionButton.setText(R.string.open_settings)
                actionButton.setOnClickListener {
                    try {
                        startActivity(Intent(Settings.ACTION_SETTINGS))
                    } catch (e: Exception) {
                        Toast.makeText(this, "설정 앱을 직접 열어주세요.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            !notificationsEnabled -> {
                actionButton.setText(R.string.allow_notifications)
                actionButton.setOnClickListener {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(
                            this,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        startActivity(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                        )
                    }
                }
            }
            else -> {
                actionButton.setText(R.string.start_pairing)
                actionButton.setOnClickListener { startPairing() }
            }
        }

        actionButton.visibility = View.VISIBLE
        refreshButton.visibility = View.VISIBLE
        configGroup.visibility = View.GONE
        startButton.visibility = View.GONE
        viewerButton.visibility = View.GONE
        stopButton.visibility = View.GONE
    }

    private fun startPairing() {
        ContextCompat.startForegroundService(this, Intent(this, PairingInputService::class.java))
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (ex: Exception) {
                Toast.makeText(
                    this,
                    "설정 → 개발자 옵션 → 무선 디버깅을 직접 열어주세요.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun startDex() {
        updateAutoFitDisplaySpec()
        val spec = displaySpecField.text.toString().trim()
        if (!Regex("\\d{3,4}x\\d{3,4}/\\d{2,3}").matches(spec)) {
            Toast.makeText(this, "화면 설정을 1920x1440/240 형식으로 입력하세요.", Toast.LENGTH_LONG).show()
            return
        }
        Prefs.setDisplaySpec(this, spec)

        DexService.start(this)
        startActivity(Intent(this, ViewerActivity::class.java))
    }

    /**
     * Uses the full physical window bounds, including areas hidden by the immersive
     * viewer. Width/height are kept even because H.264 encoders require even sizes.
     * DPI remains user-selectable through manual mode.
     */
    private fun updateAutoFitDisplaySpec() {
        val enabled = autoFitDisplay.isChecked
        displaySpecField.isEnabled = !enabled
        displaySpecField.alpha = if (enabled) 0.65f else 1f
        if (!enabled) return

        val current = displaySpecField.text.toString().trim()
        val dpi = current.substringAfter('/', "240").toIntOrNull()?.coerceIn(72, 640) ?: 240
        val bounds = windowManager.currentWindowMetrics.bounds
        val width = bounds.width().coerceAtLeast(2).let { it - it % 2 }
        val height = bounds.height().coerceAtLeast(2).let { it - it % 2 }
        // Samsung's secondary launcher renders a black desktop when a new virtual
        // display is born portrait. Always create it landscape; ViewerActivity rotates
        // the live display when the phone itself is portrait.
        val landscapeWidth = maxOf(width, height)
        val landscapeHeight = minOf(width, height)
        val spec = "${landscapeWidth}x${landscapeHeight}/$dpi"
        displaySpecField.setText(spec)
        Prefs.setDisplaySpec(this, spec)
    }

    private fun isDeveloperOptionsEnabled(): Boolean {
        return try {
            Settings.Global.getInt(
                contentResolver,
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                0
            ) == 1
        } catch (e: Exception) {
            true
        }
    }

    companion object {
        /** Set by [PairingInputService] when it brings the app forward after pairing. */
        const val EXTRA_FROM_PAIRING = "com.localdex.FROM_PAIRING"

    }
}
