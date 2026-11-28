package com.shuttlewatch.app

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : Activity() {

    companion object {
        private const val PREFS_NAME = "shuttle_watch_prefs"
        private const val KEY_INTERVAL_MS = "interval_ms"
        private const val KEY_REPEAT_COUNT = "repeat_count"
        private const val KEY_VIBRATION = "vibration_enabled"

        // 소방공무원 남자 만점 78회 = 9단계 (12.5 km/h) -> 20m / (12.5 / 3.6) = 5.76초
        private const val DEFAULT_INTERVAL_MS = 5760L
        private const val MIN_INTERVAL_MS = 2000L
        private const val MAX_INTERVAL_MS = 15000L

        private const val DEFAULT_REPEAT_COUNT = 1
        private const val MIN_REPEAT_COUNT = 1
        private const val MAX_REPEAT_COUNT = 50

        private const val TOUCH_DEBOUNCE_MS = 350L
    }

    private lateinit var tonePlayer: TonePlayer
    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null

    private var intervalMs: Long = DEFAULT_INTERVAL_MS
    private var repeatCount: Int = DEFAULT_REPEAT_COUNT
    private var vibrationEnabled: Boolean = true

    private var isRunning: Boolean = false
    private var sessionStartMs: Long = 0L
    private var currentRepIndex: Int = 0
    private var lastTouchMs: Long = 0L

    // UI Views
    private lateinit var rootContainer: FrameLayout
    private lateinit var mainPanel: FrameLayout
    private lateinit var settingsScroll: ScrollView

    private lateinit var ringView: CircularProgressView
    private lateinit var stageLabel: TextView
    private lateinit var primaryText: TextView
    private lateinit var subText: TextView
    private lateinit var hintText: TextView

    // Settings UI Views
    private lateinit var settingRepeatText: TextView
    private lateinit var settingTimeText: TextView
    private lateinit var settingVibButton: TextView

    private val frameRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val now = SystemClock.elapsedRealtime()
            val totalDurationMs = intervalMs * repeatCount
            val elapsedTotalMs = now - sessionStartMs

            if (elapsedTotalMs >= totalDurationMs) {
                finishSession()
                return
            }

            val repIdx = (elapsedTotalMs / intervalMs).toInt()
            if (repIdx > currentRepIndex && repIdx < repeatCount) {
                currentRepIndex = repIdx
                tonePlayer.playTurn()
                vibrateShort(50L)
            }

            val elapsedInRepMs = elapsedTotalMs - (currentRepIndex * intervalMs)
            val remainingMs = (intervalMs - elapsedInRepMs).coerceAtLeast(0L)
            val progress = (elapsedInRepMs.toFloat() / intervalMs.toFloat()).coerceIn(0f, 1f)

            ringView.setProgress(progress, remainingMs <= 1000L)
            primaryText.text = String.format(Locale.US, "%.2f", remainingMs / 1000.0)
            subText.text = "${currentRepIndex + 1} / $repeatCount 구간"

            handler.postDelayed(this, 16L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 화면 꺼짐 방지 (상시 유지)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        tonePlayer = TonePlayer()
        loadPrefs()

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        mainPanel = buildMainPanel()
        settingsScroll = buildSettingsPanel()
        settingsScroll.visibility = View.GONE

        rootContainer.addView(
            mainPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        rootContainer.addView(
            settingsScroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        setContentView(rootContainer)
        refreshIdleUi()
    }

    override fun onPause() {
        super.onPause()
        if (!isRunning) {
            releaseWakeLock()
        }
    }

    override fun onDestroy() {
        stopSession(silent = true)
        tonePlayer.release()
        super.onDestroy()
    }

    private fun buildMainPanel(): FrameLayout {
        val panel = FrameLayout(this)

        ringView = CircularProgressView(this)
        panel.addView(
            ringView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // 중앙 전체 터치 영역
        val touchLayer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(dp(20), dp(22), dp(20), dp(46))
            setOnClickListener {
                val now = SystemClock.elapsedRealtime()
                if (now - lastTouchMs < TOUCH_DEBOUNCE_MS) return@setOnClickListener
                lastTouchMs = now
                if (isRunning) {
                    stopSession(silent = false)
                } else {
                    startSession()
                }
            }
        }

        stageLabel = TextView(this).apply {
            setTextColor(Color.parseColor("#80D8FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }

        primaryText = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(2))
        }

        subText = TextView(this).apply {
            setTextColor(Color.parseColor("#B0BEC5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
        }

        hintText = TextView(this).apply {
            setTextColor(Color.parseColor("#00E676"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }

        touchLayer.addView(stageLabel)
        touchLayer.addView(primaryText)
        touchLayer.addView(subText)
        touchLayer.addView(hintText)

        panel.addView(
            touchLayer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // 하단 설정 버튼
        val settingsBtn = makePillButton("⚙ 설정", Color.parseColor("#1E293B"), Color.WHITE, 12f).apply {
            setPadding(dp(16), dp(6), dp(16), dp(6))
            setOnClickListener {
                if (isRunning) stopSession(silent = true)
                openSettings()
            }
        }
        val btnParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            bottomMargin = dp(12)
        }
        panel.addView(settingsBtn, btnParams)

        return panel
    }

    private fun buildSettingsPanel(): ScrollView {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            isVerticalScrollBarEnabled = false
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(26), dp(22), dp(34))
        }

        val title = TextView(this).apply {
            text = "왕오달 설정"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(10))
        }
        container.addView(title)

        // 1. 반복 횟수 설정
        container.addView(makeSectionLabel("구간 반복 횟수 (1~50)"))

        val repeatRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(6))
        }
        val repMinus = makeCircleBtn("-", Color.parseColor("#37474F")) {
            updateRepeat(repeatCount - 1)
        }
        settingRepeatText = TextView(this).apply {
            setTextColor(Color.parseColor("#00E676"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = dp(64)
        }
        val repPlus = makeCircleBtn("+", Color.parseColor("#37474F")) {
            updateRepeat(repeatCount + 1)
        }
        repeatRow.addView(repMinus)
        repeatRow.addView(settingRepeatText)
        repeatRow.addView(repPlus)
        container.addView(repeatRow)

        val quickRepRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(12))
        }
        listOf(1, 5, 10, 20).forEach { cnt ->
            val chip = makePillButton("${cnt}회", Color.parseColor("#1E293B"), Color.WHITE, 11f).apply {
                setOnClickListener { updateRepeat(cnt) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            }
            quickRepRow.addView(chip, lp)
        }
        container.addView(quickRepRow)

        // 2. 구간 시간 프리셋
        container.addView(makeSectionLabel("만점 구간 프리셋"))

        val presets = listOf(
            Triple("9단계 만점 (5.76초)", 5760L, "#00695C"),
            Triple("10단계 여유 (5.54초)", 5540L, "#1565C0"),
            Triple("8단계 직전 (6.00초)", 6000L, "#455A64")
        )
        presets.forEach { (label, ms, colorHex) ->
            val btn = makePillButton(label, Color.parseColor(colorHex), Color.WHITE, 12f).apply {
                setOnClickListener { updateInterval(ms) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
            }
            container.addView(btn, lp)
        }

        // 3. 시간 미세 조정
        val fineHeader = makeSectionLabel("시간 미세조정 (0.01초)").apply {
            setPadding(0, dp(12), 0, dp(4))
        }
        container.addView(fineHeader)

        settingTimeText = TextView(this).apply {
            setTextColor(Color.parseColor("#80D8FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(6))
        }
        container.addView(settingTimeText)

        val fineRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(12))
        }
        listOf(
            "-0.1" to -100L,
            "-0.01" to -10L,
            "+0.01" to 10L,
            "+0.1" to 100L
        ).forEach { (txt, delta) ->
            val b = makePillButton(txt, Color.parseColor("#263238"), Color.WHITE, 11f).apply {
                setOnClickListener { updateInterval(intervalMs + delta) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            }
            fineRow.addView(b, lp)
        }
        container.addView(fineRow)

        // 4. 진동 토글 & 소리 테스트
        settingVibButton = makePillButton("진동: ON", Color.parseColor("#263238"), Color.WHITE, 12f).apply {
            setOnClickListener {
                vibrationEnabled = !vibrationEnabled
                savePrefs()
                refreshSettingsUi()
            }
        }
        container.addView(
            settingVibButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        )

        val testRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(12))
        }
        val testStart = makePillButton("시작음", Color.parseColor("#37474F"), Color.WHITE, 11f).apply {
            setOnClickListener {
                tonePlayer.playStart()
                vibrateShort(60L)
            }
        }
        val testEnd = makePillButton("종료음", Color.parseColor("#37474F"), Color.WHITE, 11f).apply {
            setOnClickListener {
                tonePlayer.playEnd()
                vibrateDouble()
            }
        }
        testRow.addView(
            testStart,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
        )
        testRow.addView(testEnd)
        container.addView(testRow)

        // 완료 버튼
        val doneBtn = makePillButton("저장 후 닫기", Color.parseColor("#00C853"), Color.BLACK, 13f).apply {
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener { closeSettings() }
        }
        container.addView(
            doneBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        scroll.addView(container)
        return scroll
    }

    private fun startSession() {
        isRunning = true
        currentRepIndex = 0
        sessionStartMs = SystemClock.elapsedRealtime()
        acquireWakeLock()

        tonePlayer.playStart()
        vibrateShort(70L)

        stageLabel.text = "${getStageName(intervalMs)} · ${formatSec(intervalMs)}초"
        hintText.text = "터치 시 정지"
        hintText.setTextColor(Color.parseColor("#FF8A65"))

        handler.removeCallbacks(frameRunnable)
        handler.post(frameRunnable)
    }

    private fun finishSession() {
        isRunning = false
        handler.removeCallbacks(frameRunnable)
        releaseWakeLock()

        tonePlayer.playEnd()
        vibrateDouble()

        ringView.setComplete()
        primaryText.text = "완료"
        subText.text = "$repeatCount / $repeatCount 구간 완료"
        hintText.text = "터치하여 다시 시작"
        hintText.setTextColor(Color.parseColor("#00E676"))
    }

    private fun stopSession(silent: Boolean) {
        isRunning = false
        handler.removeCallbacks(frameRunnable)
        releaseWakeLock()
        if (!silent) {
            vibrateShort(35L)
        }
        refreshIdleUi()
    }

    private fun refreshIdleUi() {
        ringView.setIdle()
        stageLabel.text = "${getStageName(intervalMs)} · ${formatSec(intervalMs)}초"
        primaryText.text = formatSec(intervalMs)
        subText.text = "반복 ${repeatCount}회"
        hintText.text = "화면을 터치해 시작"
        hintText.setTextColor(Color.parseColor("#00E676"))
    }

    private fun openSettings() {
        refreshSettingsUi()
        settingsScroll.scrollTo(0, 0)
        settingsScroll.visibility = View.VISIBLE
        mainPanel.visibility = View.GONE
    }

    private fun closeSettings() {
        settingsScroll.visibility = View.GONE
        mainPanel.visibility = View.VISIBLE
        refreshIdleUi()
    }

    private fun refreshSettingsUi() {
        settingRepeatText.text = "${repeatCount}회"
        settingTimeText.text = "${formatSec(intervalMs)}초 (${getStageName(intervalMs)})"
        settingVibButton.text = if (vibrationEnabled) "진동 알림: ON" else "진동 알림: OFF"
    }

    private fun updateRepeat(newCount: Int) {
        repeatCount = newCount.coerceIn(MIN_REPEAT_COUNT, MAX_REPEAT_COUNT)
        savePrefs()
        refreshSettingsUi()
    }

    private fun updateInterval(newMs: Long) {
        intervalMs = newMs.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
        savePrefs()
        refreshSettingsUi()
    }

    private fun getStageName(ms: Long): String {
        return when (ms) {
            5760L -> "9단계 만점"
            5540L -> "10단계 여유"
            6000L -> "8단계"
            else -> "사용자 지정"
        }
    }

    private fun formatSec(ms: Long): String {
        return String.format(Locale.US, "%.2f", ms / 1000.0)
    }

    private fun loadPrefs() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        intervalMs = prefs.getLong(KEY_INTERVAL_MS, DEFAULT_INTERVAL_MS)
            .coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
        repeatCount = prefs.getInt(KEY_REPEAT_COUNT, DEFAULT_REPEAT_COUNT)
            .coerceIn(MIN_REPEAT_COUNT, MAX_REPEAT_COUNT)
        vibrationEnabled = prefs.getBoolean(KEY_VIBRATION, true)
    }

    private fun savePrefs() {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putLong(KEY_INTERVAL_MS, intervalMs)
            .putInt(KEY_REPEAT_COUNT, repeatCount)
            .putBoolean(KEY_VIBRATION, vibrationEnabled)
            .apply()
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "ShuttleWatch::IntervalTimerWakeLock"
                )
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(15 * 60 * 1000L)
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Throwable) {
        }
    }

    private fun vibrateShort(ms: Long) {
        if (!vibrationEnabled) return
        val vibrator = getVibrator() ?: return
        try {
            vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Throwable) {
        }
    }

    private fun vibrateDouble() {
        if (!vibrationEnabled) return
        val vibrator = getVibrator() ?: return
        try {
            val timings = longArrayOf(0L, 120L, 70L, 180L)
            vibrator.vibrate(VibrationEffect.createWaveform(timings, -1))
        } catch (_: Throwable) {
        }
    }

    @Suppress("DEPRECATION")
    private fun getVibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private fun makeSectionLabel(textStr: String): TextView {
        return TextView(this).apply {
            text = textStr
            setTextColor(Color.parseColor("#90A4AE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(2))
        }
    }

    private fun makePillButton(textStr: String, bgColor: Int, textColor: Int, sp: Float): TextView {
        return TextView(this).apply {
            text = textStr
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(18).toFloat()
            }
            isClickable = true
            isFocusable = true
        }
    }

    private fun makeCircleBtn(textStr: String, bgColor: Int, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = textStr
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(bgColor)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).roundToInt()
    }

    private class CircularProgressView(context: Context) : View(context) {
        private val strokeWidthPx = 8f * context.resources.displayMetrics.density
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
            color = Color.parseColor("#1F2937")
        }
        private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
            strokeCap = Paint.Cap.ROUND
            color = Color.parseColor("#00E676")
        }
        private val arcBounds = RectF()
        private var sweepAngle = 0f

        fun setIdle() {
            sweepAngle = 0f
            progressPaint.color = Color.parseColor("#29B6F6")
            invalidate()
        }

        fun setProgress(fraction: Float, warning: Boolean) {
            sweepAngle = 360f * fraction
            progressPaint.color = if (warning) {
                Color.parseColor("#FFB300")
            } else {
                Color.parseColor("#00E676")
            }
            invalidate()
        }

        fun setComplete() {
            sweepAngle = 360f
            progressPaint.color = Color.parseColor("#00E676")
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val pad = strokeWidthPx / 2f + 4f
            arcBounds.set(pad, pad, width - pad, height - pad)
            canvas.drawArc(arcBounds, 0f, 360f, false, trackPaint)
            if (sweepAngle > 0f) {
                canvas.drawArc(arcBounds, -90f, sweepAngle, false, progressPaint)
            }
        }
    }
}
