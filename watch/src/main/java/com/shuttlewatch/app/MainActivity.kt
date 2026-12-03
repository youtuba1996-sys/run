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
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

class MainActivity : Activity() {

    companion object {
        private const val PREFS_NAME = "shuttle_watch_v3_prefs"
        private const val KEY_INTERVAL_MS = "interval_ms"
        private const val KEY_REPEAT_COUNT = "repeat_count"
        private const val KEY_VIBRATION = "vibration_enabled"
        private const val KEY_OUTPUT_PHONE = "output_to_phone"
        private const val KEY_TOTAL_ENABLED = "total_time_enabled"
        private const val KEY_TOTAL_DURATION_MS = "total_duration_ms"

        // 소방공무원 남자 만점 78회 = 9단계 (12.5 km/h) -> 20m / (12.5 / 3.6) = 5.76초
        private const val DEFAULT_INTERVAL_MS = 5760L
        private const val MIN_INTERVAL_MS = 2000L
        private const val MAX_INTERVAL_MS = 15000L

        private const val DEFAULT_REPEAT_COUNT = 1
        private const val MIN_REPEAT_COUNT = 1
        private const val MAX_REPEAT_COUNT = 50

        // 총 시간 기본값: 30분
        private const val DEFAULT_TOTAL_DURATION_MS = 30 * 60 * 1000L
        private const val MIN_TOTAL_DURATION_MS = 30 * 1000L
        private const val MAX_TOTAL_DURATION_MS = 120 * 60 * 1000L

        private const val TOUCH_DEBOUNCE_MS = 220L
    }

    private lateinit var toneEngine: LowLatencyToneEngine
    private lateinit var phoneBridge: PhoneBridgeClient
    private val uiHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null

    // Saved settings
    private var intervalMs: Long = DEFAULT_INTERVAL_MS
    private var repeatCount: Int = DEFAULT_REPEAT_COUNT
    private var vibrationEnabled: Boolean = true
    private var outputToPhone: Boolean = true
    private var totalTimeEnabled: Boolean = true
    private var totalDurationMs: Long = DEFAULT_TOTAL_DURATION_MS

    // Runtime state
    private var isRunning: Boolean = false
    private var setStartElapsedMs: Long = 0L
    private var setStartUptimeMs: Long = 0L
    private var activeEffectiveRepeats: Int = 1
    private var activeEndsWithTotalComplete: Boolean = false
    private var currentRepIndex: Int = 0
    private var lastTouchDownMs: Long = 0L

    // Total countdown state (starts on FIRST shuttle tap after entering app or after reset)
    private var hasTotalStarted: Boolean = false
    private var totalStartElapsedMs: Long = 0L
    private var isTotalFinished: Boolean = false

    // UI Views
    private lateinit var rootContainer: FrameLayout
    private lateinit var mainCanvasView: ZeroLagWatchCanvasView
    private lateinit var settingsScroll: ScrollView

    // Settings UI Views
    private lateinit var settingOutputBtn: TextView
    private lateinit var settingTotalToggleBtn: TextView
    private lateinit var settingTotalTimeText: TextView
    private lateinit var settingRepeatText: TextView
    private lateinit var settingTimeText: TextView
    private lateinit var settingVibButton: TextView

    private val frameRunnable = object : Runnable {
        override fun run() {
            val nowElapsed = SystemClock.elapsedRealtime()

            // 1. Evaluate total countdown if enabled and started
            var totalRemainingMs = totalDurationMs
            if (totalTimeEnabled) {
                if (isTotalFinished) {
                    totalRemainingMs = 0L
                } else if (hasTotalStarted) {
                    val totalElapsed = nowElapsed - totalStartElapsedMs
                    totalRemainingMs = (totalDurationMs - totalElapsed).coerceAtLeast(0L)
                    // B안: 휴식 대기 중(!isRunning) 총시간 00:00 도달 시 즉시 총시간 종료 처리
                    if (totalRemainingMs == 0L && !isRunning) {
                        handleIdleTotalExpired()
                    }
                }
            }

            // 2. Evaluate active shuttle interval set
            if (isRunning) {
                val activeTotalSetMs = intervalMs * activeEffectiveRepeats
                val elapsedInSet = nowElapsed - setStartElapsedMs

                if (elapsedInSet >= activeTotalSetMs) {
                    finishShuttleSet(nowElapsed)
                } else {
                    val repIdx = (elapsedInSet / intervalMs).toInt()
                    if (repIdx > currentRepIndex && repIdx < activeEffectiveRepeats) {
                        currentRepIndex = repIdx
                        vibrateShort(45L)
                    }
                    val elapsedInRep = elapsedInSet - (currentRepIndex * intervalMs)
                    val repRemainingMs = (intervalMs - elapsedInRep).coerceAtLeast(0L)
                    val progress = (elapsedInRep.toFloat() / intervalMs.toFloat()).coerceIn(0f, 1f)

                    mainCanvasView.updateState(
                        mode = ZeroLagWatchCanvasView.MODE_RUNNING,
                        intervalMs = intervalMs,
                        repRemainingMs = repRemainingMs,
                        progress = progress,
                        currentRep = currentRepIndex + 1,
                        totalReps = activeEffectiveRepeats,
                        totalEnabled = totalTimeEnabled,
                        totalRemainingMs = totalRemainingMs,
                        isTotalFinished = isTotalFinished,
                        outputToPhone = outputToPhone,
                        phoneConnected = phoneBridge.isPhoneConnected
                    )
                }
            } else {
                mainCanvasView.updateState(
                    mode = if (isTotalFinished) ZeroLagWatchCanvasView.MODE_TOTAL_DONE else ZeroLagWatchCanvasView.MODE_IDLE,
                    intervalMs = intervalMs,
                    repRemainingMs = intervalMs,
                    progress = 0f,
                    currentRep = 1,
                    totalReps = repeatCount,
                    totalEnabled = totalTimeEnabled,
                    totalRemainingMs = totalRemainingMs,
                    isTotalFinished = isTotalFinished,
                    outputToPhone = outputToPhone,
                    phoneConnected = phoneBridge.isPhoneConnected
                )
            }

            uiHandler.postDelayed(this, 16L)
        }
    }

    private val nodePollRunnable = object : Runnable {
        override fun run() {
            phoneBridge.refreshNodes()
            uiHandler.postDelayed(this, 4000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 화면 꺼짐 방지 (상시 유지)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        loadPrefs()
        toneEngine = LowLatencyToneEngine(this)
        phoneBridge = PhoneBridgeClient(this)

        // Watch audio keep-alive if watch-speaker mode is active
        toneEngine.setKeepAlive(!outputToPhone)

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        mainCanvasView = ZeroLagWatchCanvasView(this)
        settingsScroll = buildSettingsPanel().apply {
            visibility = View.GONE
        }

        rootContainer.addView(
            mainCanvasView,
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

        phoneBridge.refreshNodes { connected ->
            if (connected && outputToPhone) {
                phoneBridge.sendArmKeepAlive(true)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        uiHandler.removeCallbacks(frameRunnable)
        uiHandler.post(frameRunnable)
        uiHandler.removeCallbacks(nodePollRunnable)
        uiHandler.post(nodePollRunnable)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(nodePollRunnable)
        if (!isRunning) {
            releaseWakeLock()
        }
    }

    override fun onDestroy() {
        stopShuttleSet(silent = true)
        uiHandler.removeCallbacksAndMessages(null)
        if (outputToPhone) {
            phoneBridge.sendArmKeepAlive(false)
        }
        toneEngine.release()
        phoneBridge.release()
        super.onDestroy()
    }

    /**
     * Triggered directly on MotionEvent.ACTION_DOWN for zero touch-up lag.
     */
    private fun onMainCenterTouchDown() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTouchDownMs < TOUCH_DEBOUNCE_MS) return
        lastTouchDownMs = now

        if (isRunning) {
            stopShuttleSet(silent = false)
            return
        }

        if (totalTimeEnabled && isTotalFinished) {
            // 총 시간이 00:00으로 완료된 상태에서는 오작동 방지를 위해 짧은 진동으로 리셋 유도
            vibrateShort(30L)
            return
        }

        startShuttleSet(now)
    }

    private fun startShuttleSet(nowElapsed: Long) {
        val nowUptime = SystemClock.uptimeMillis()

        // 앱 진입 후 첫 번째 왕복 시작 터치 순간부터 총 시간 카운트다운 개시
        if (totalTimeEnabled && !hasTotalStarted) {
            hasTotalStarted = true
            totalStartElapsedMs = nowElapsed
            isTotalFinished = false
        }

        val currentTotalRemainingMs = if (totalTimeEnabled) {
            (totalDurationMs - (nowElapsed - totalStartElapsedMs)).coerceAtLeast(1L)
        } else {
            Long.MAX_VALUE
        }

        // B안 계산: 총 시간이 00:00에 도달하더라도 진행 중인 마지막 1구간까지는 완료
        val maxIntervalsForTotal = if (totalTimeEnabled) {
            (((currentTotalRemainingMs - 1L) / intervalMs) + 1L).toInt().coerceAtLeast(1)
        } else {
            repeatCount
        }

        activeEffectiveRepeats = minOf(repeatCount, maxIntervalsForTotal)
        activeEndsWithTotalComplete = totalTimeEnabled && (activeEffectiveRepeats * intervalMs >= currentTotalRemainingMs)

        isRunning = true
        currentRepIndex = 0
        setStartElapsedMs = nowElapsed
        setStartUptimeMs = nowUptime
        acquireWakeLock()

        if (outputToPhone) {
            phoneBridge.sendStart(
                intervalMs = intervalMs,
                effectiveRepeats = activeEffectiveRepeats,
                endsWithTotalComplete = activeEndsWithTotalComplete
            )
        } else {
            toneEngine.setKeepAlive(true)
            toneEngine.playStartImmediate()
            toneEngine.scheduleSet(
                startUptimeMs = nowUptime,
                intervalMs = intervalMs,
                effectiveRepeats = activeEffectiveRepeats,
                endsWithTotalComplete = activeEndsWithTotalComplete
            )
        }

        vibrateShort(65L)
    }

    private fun finishShuttleSet(nowElapsed: Long) {
        isRunning = false
        releaseWakeLock()
        toneEngine.cancelScheduled()

        if (activeEndsWithTotalComplete) {
            isTotalFinished = true
            vibrateTriple()
        } else {
            // Check if total time happened to expire right as the set ended
            if (totalTimeEnabled && hasTotalStarted) {
                val rem = totalDurationMs - (nowElapsed - totalStartElapsedMs)
                if (rem <= 0L) {
                    isTotalFinished = true
                }
            }
            vibrateDouble()
        }
    }

    private fun stopShuttleSet(silent: Boolean) {
        val wasRunning = isRunning
        isRunning = false
        releaseWakeLock()
        toneEngine.cancelScheduled()

        if (wasRunning && outputToPhone) {
            phoneBridge.sendStop()
        }
        if (!silent) {
            vibrateShort(35L)
        }
    }

    private fun handleIdleTotalExpired() {
        isTotalFinished = true
        if (outputToPhone) {
            phoneBridge.sendTotalEnd()
        } else {
            toneEngine.playTotalEndImmediate()
        }
        vibrateTriple()
    }

    private fun resetTotalTimer() {
        if (isRunning) {
            stopShuttleSet(silent = true)
        }
        hasTotalStarted = false
        totalStartElapsedMs = 0L
        isTotalFinished = false
        vibrateShort(45L)
    }

    private fun buildSettingsPanel(): ScrollView {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            isVerticalScrollBarEnabled = false
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(24), dp(20), dp(34))
        }

        val title = TextView(this).apply {
            text = "왕오달 설정"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(8))
        }
        container.addView(title)

        // 1. 소리 출력 위치 (핸드폰 / 워치)
        container.addView(makeSectionLabel("알림음 출력 위치"))
        settingOutputBtn = makePillButton("소리 출력: 핸드폰", Color.parseColor("#00695C"), Color.WHITE, 12f).apply {
            setOnClickListener {
                outputToPhone = !outputToPhone
                toneEngine.setKeepAlive(!outputToPhone)
                if (outputToPhone) {
                    phoneBridge.sendArmKeepAlive(true)
                } else {
                    phoneBridge.sendArmKeepAlive(false)
                }
                savePrefs()
                refreshSettingsUi()
            }
        }
        container.addView(
            settingOutputBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(3); bottomMargin = dp(10) }
        )

        // 2. 총 시간 설정 (기본값 30분)
        container.addView(makeSectionLabel("총 시간 설정 (첫 왕복 시작 시 작동)"))
        settingTotalToggleBtn = makePillButton("총 시간: ON (30분)", Color.parseColor("#1E293B"), Color.WHITE, 12f).apply {
            setOnClickListener {
                totalTimeEnabled = !totalTimeEnabled
                resetTotalTimer()
                savePrefs()
                refreshSettingsUi()
            }
        }
        container.addView(
            settingTotalToggleBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(3) }
        )

        settingTotalTimeText = TextView(this).apply {
            setTextColor(Color.parseColor("#FFD54F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(4))
        }
        container.addView(settingTotalTimeText)

        val totalPresetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(4))
        }
        listOf(5, 10, 20, 30).forEach { mins ->
            val chip = makePillButton("${mins}분", Color.parseColor("#1E293B"), Color.WHITE, 11f).apply {
                setOnClickListener { updateTotalDuration(mins * 60 * 1000L) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(2); marginEnd = dp(2) }
            totalPresetRow.addView(chip, lp)
        }
        container.addView(totalPresetRow)

        val totalFineRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(10))
        }
        listOf(
            "-1분" to -60_000L,
            "-30초" to -30_000L,
            "+30초" to 30_000L,
            "+1분" to 60_000L
        ).forEach { (txt, delta) ->
            val b = makePillButton(txt, Color.parseColor("#263238"), Color.WHITE, 11f).apply {
                setOnClickListener { updateTotalDuration(totalDurationMs + delta) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(2); marginEnd = dp(2) }
            totalFineRow.addView(b, lp)
        }
        container.addView(totalFineRow)

        // 3. 구간 반복 횟수
        container.addView(makeSectionLabel("구간 반복 횟수 (1~50)"))
        val repeatRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(4))
        }
        val repMinus = makeCircleBtn("-", Color.parseColor("#37474F")) {
            updateRepeat(repeatCount - 1)
        }
        settingRepeatText = TextView(this).apply {
            setTextColor(Color.parseColor("#00E676"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = dp(60)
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
            setPadding(0, 0, 0, dp(10))
        }
        listOf(1, 5, 10, 20).forEach { cnt ->
            val chip = makePillButton("${cnt}회", Color.parseColor("#1E293B"), Color.WHITE, 11f).apply {
                setOnClickListener { updateRepeat(cnt) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(2); marginEnd = dp(2) }
            quickRepRow.addView(chip, lp)
        }
        container.addView(quickRepRow)

        // 4. 만점 구간 시간 프리셋 & 미세조정
        container.addView(makeSectionLabel("구간 시간 프리셋"))
        val presets = listOf(
            Triple("9단계 만점 (5.76초)", 5760L, "#00695C"),
            Triple("10단계 여유 (5.54초)", 5540L, "#1565C0"),
            Triple("8단계 직전 (6.00초)", 6000L, "#455A64")
        )
        presets.forEach { (label, ms, colorHex) ->
            val btn = makePillButton(label, Color.parseColor(colorHex), Color.WHITE, 12f).apply {
                setOnClickListener { updateInterval(ms) }
            }
            container.addView(
                btn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            )
        }

        settingTimeText = TextView(this).apply {
            setTextColor(Color.parseColor("#80D8FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(4))
        }
        container.addView(settingTimeText)

        val fineRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(10))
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
            ).apply { marginStart = dp(2); marginEnd = dp(2) }
            fineRow.addView(b, lp)
        }
        container.addView(fineRow)

        // 5. 진동 & 소리 테스트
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
            ).apply { topMargin = dp(2) }
        )

        val testRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(10))
        }
        val testStart = makePillButton("시작음", Color.parseColor("#37474F"), Color.WHITE, 11f).apply {
            setOnClickListener {
                if (outputToPhone) phoneBridge.sendTestTone("START") else toneEngine.playStartImmediate()
                vibrateShort(50L)
            }
        }
        val testEnd = makePillButton("종료음", Color.parseColor("#37474F"), Color.WHITE, 11f).apply {
            setOnClickListener {
                if (outputToPhone) phoneBridge.sendTestTone("END") else toneEngine.playEndImmediate()
                vibrateDouble()
            }
        }
        val testTotal = makePillButton("총종료음", Color.parseColor("#37474F"), Color.WHITE, 11f).apply {
            setOnClickListener {
                if (outputToPhone) phoneBridge.sendTestTone("TOTAL_END") else toneEngine.playTotalEndImmediate()
                vibrateTriple()
            }
        }
        testRow.addView(testStart, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) })
        testRow.addView(testEnd, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) })
        testRow.addView(testTotal)
        container.addView(testRow)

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

    private fun openSettings() {
        if (isRunning) {
            stopShuttleSet(silent = true)
        }
        refreshSettingsUi()
        settingsScroll.scrollTo(0, 0)
        settingsScroll.visibility = View.VISIBLE
        mainCanvasView.visibility = View.GONE
    }

    private fun closeSettings() {
        settingsScroll.visibility = View.GONE
        mainCanvasView.visibility = View.VISIBLE
    }

    private fun refreshSettingsUi() {
        if (outputToPhone) {
            settingOutputBtn.text = if (phoneBridge.isPhoneConnected) {
                "소리 출력: 핸드폰 (연결됨)"
            } else {
                "소리 출력: 핸드폰 (연결 대기)"
            }
            (settingOutputBtn.background as? GradientDrawable)?.setColor(Color.parseColor("#00695C"))
        } else {
            settingOutputBtn.text = "소리 출력: 워치 단독"
            (settingOutputBtn.background as? GradientDrawable)?.setColor(Color.parseColor("#1565C0"))
        }

        settingTotalToggleBtn.text = if (totalTimeEnabled) "총 시간 기능: ON" else "총 시간 기능: OFF"
        val totSec = totalDurationMs / 1000L
        val mm = totSec / 60L
        val ss = totSec % 60L
        settingTotalTimeText.text = String.format("%02d분 %02d초", mm, ss)

        settingRepeatText.text = "${repeatCount}회"
        val stageName = when (intervalMs) {
            5760L -> "9단계 만점"
            5540L -> "10단계 여유"
            6000L -> "8단계"
            else -> "사용자 지정"
        }
        settingTimeText.text = String.format("%.2f초 (%s)", intervalMs / 1000.0, stageName)
        settingVibButton.text = if (vibrationEnabled) "진동 알림: ON" else "진동 알림: OFF"
    }

    private fun updateTotalDuration(newMs: Long) {
        totalDurationMs = newMs.coerceIn(MIN_TOTAL_DURATION_MS, MAX_TOTAL_DURATION_MS)
        resetTotalTimer()
        savePrefs()
        refreshSettingsUi()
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

    private fun loadPrefs() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        intervalMs = prefs.getLong(KEY_INTERVAL_MS, DEFAULT_INTERVAL_MS).coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
        repeatCount = prefs.getInt(KEY_REPEAT_COUNT, DEFAULT_REPEAT_COUNT).coerceIn(MIN_REPEAT_COUNT, MAX_REPEAT_COUNT)
        vibrationEnabled = prefs.getBoolean(KEY_VIBRATION, true)
        outputToPhone = prefs.getBoolean(KEY_OUTPUT_PHONE, true)
        totalTimeEnabled = prefs.getBoolean(KEY_TOTAL_ENABLED, true)
        totalDurationMs = prefs.getLong(KEY_TOTAL_DURATION_MS, DEFAULT_TOTAL_DURATION_MS).coerceIn(MIN_TOTAL_DURATION_MS, MAX_TOTAL_DURATION_MS)
    }

    private fun savePrefs() {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putLong(KEY_INTERVAL_MS, intervalMs)
            .putInt(KEY_REPEAT_COUNT, repeatCount)
            .putBoolean(KEY_VIBRATION, vibrationEnabled)
            .putBoolean(KEY_OUTPUT_PHONE, outputToPhone)
            .putBoolean(KEY_TOTAL_ENABLED, totalTimeEnabled)
            .putLong(KEY_TOTAL_DURATION_MS, totalDurationMs)
            .apply()
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ShuttleWatch::TimerWakeLock")
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(45 * 60 * 1000L)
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
            vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0L, 110L, 60L, 170L), -1))
        } catch (_: Throwable) {
        }
    }

    private fun vibrateTriple() {
        if (!vibrationEnabled) return
        val vibrator = getVibrator() ?: return
        try {
            vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0L, 110L, 55L, 110L, 55L, 240L), -1))
        } catch (_: Throwable) {
        }
    }

    @Suppress("DEPRECATION")
    private fun getVibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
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
            setPadding(0, dp(3), 0, dp(2))
        }
    }

    private fun makePillButton(textStr: String, bgColor: Int, textColor: Int, sp: Float): TextView {
        return TextView(this).apply {
            text = textStr
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(7), dp(10), dp(7))
            stateListAnimator = null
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
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(bgColor)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    /**
     * Single hardware-accelerated Canvas View with ZERO per-frame heap allocations
     * and instant ACTION_DOWN touch detection.
     */
    private inner class ZeroLagWatchCanvasView(context: Context) : View(context) {

        private val d = context.resources.displayMetrics.density
        private val strokePx = 7.5f * d

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            color = Color.parseColor("#1E293B")
        }
        private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            strokeCap = Paint.Cap.ROUND
            color = Color.parseColor("#29B6F6")
        }
        private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 10.5f * d
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            color = Color.parseColor("#00E676")
        }
        private val totalTimePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 14f * d
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            color = Color.parseColor("#FFD54F")
        }
        private val heroPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 36f * d
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            color = Color.WHITE
        }
        private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 12.5f * d
            textAlign = Paint.Align.CENTER
            color = Color.parseColor("#B0BEC5")
        }
        private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11f * d
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            color = Color.parseColor("#00E676")
        }
        private val btnBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#1E293B")
        }
        private val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11f * d
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            color = Color.WHITE
        }

        private val arcBounds = RectF()
        private val resetBtnRect = RectF()
        private val settingsBtnRect = RectF()

        // Pre-allocated char buffers for zero-GC rendering
        private val heroBuf = CharArray(16)
        private var heroLen = 0
        private val totalBuf = CharArray(16)
        private var totalLen = 0
        private val subBuf = CharArray(24)
        private var subLen = 0

        private var mode = MODE_IDLE
        private var sweepAngle = 0f
        private var outputToPhone = true
        private var phoneConnected = false
        private var totalEnabled = true
        private var isTotalFinished = false

        fun updateState(
            mode: Int,
            intervalMs: Long,
            repRemainingMs: Long,
            progress: Float,
            currentRep: Int,
            totalReps: Int,
            totalEnabled: Boolean,
            totalRemainingMs: Long,
            isTotalFinished: Boolean,
            outputToPhone: Boolean,
            phoneConnected: Boolean
        ) {
            this.mode = mode
            this.outputToPhone = outputToPhone
            this.phoneConnected = phoneConnected
            this.totalEnabled = totalEnabled
            this.isTotalFinished = isTotalFinished

            when (mode) {
                MODE_IDLE -> {
                    sweepAngle = 0f
                    progressPaint.color = Color.parseColor("#29B6F6")
                }
                MODE_RUNNING -> {
                    sweepAngle = 360f * progress
                    progressPaint.color = if (repRemainingMs <= 1000L) {
                        Color.parseColor("#FFB300")
                    } else {
                        Color.parseColor("#00E676")
                    }
                }
                MODE_TOTAL_DONE -> {
                    sweepAngle = 360f
                    progressPaint.color = Color.parseColor("#FF5252")
                }
            }

            // Format hero seconds (SS.cc) without allocating Strings
            val displayMs = if (mode == MODE_RUNNING) repRemainingMs else intervalMs
            val centis = (displayMs / 10L).toInt().coerceAtLeast(0)
            val secs = centis / 100
            val remC = centis % 100
            var idx = 0
            if (secs >= 10) {
                heroBuf[idx++] = ('0'.code + (secs / 10)).toChar()
            }
            heroBuf[idx++] = ('0'.code + (secs % 10)).toChar()
            heroBuf[idx++] = '.'
            heroBuf[idx++] = ('0'.code + (remC / 10)).toChar()
            heroBuf[idx++] = ('0'.code + (remC % 10)).toChar()
            heroLen = idx

            // Format total time (MM:SS) without allocating Strings
            if (totalEnabled) {
                val totSecs = ((totalRemainingMs + 999L) / 1000L).toInt().coerceAtLeast(0)
                val mm = totSecs / 60
                val ss = totSecs % 60
                var tIdx = 0
                if (mm >= 100) {
                    totalBuf[tIdx++] = ('0'.code + (mm / 100)).toChar()
                }
                totalBuf[tIdx++] = ('0'.code + ((mm / 10) % 10)).toChar()
                totalBuf[tIdx++] = ('0'.code + (mm % 10)).toChar()
                totalBuf[tIdx++] = ':'
                totalBuf[tIdx++] = ('0'.code + (ss / 10)).toChar()
                totalBuf[tIdx++] = ('0'.code + (ss % 10)).toChar()
                totalLen = tIdx

                totalTimePaint.color = when {
                    isTotalFinished || totSecs == 0 -> Color.parseColor("#FF5252")
                    totSecs <= 60 -> Color.parseColor("#FF8A65")
                    else -> Color.parseColor("#FFD54F")
                }
            }

            // Format repetition indicator (cur / total)
            var sIdx = 0
            if (mode == MODE_RUNNING) {
                sIdx = writeIntChars(subBuf, sIdx, currentRep)
                subBuf[sIdx++] = ' '
                subBuf[sIdx++] = '/'
                subBuf[sIdx++] = ' '
                sIdx = writeIntChars(subBuf, sIdx, totalReps)
            } else {
                sIdx = writeIntChars(subBuf, sIdx, totalReps)
                subBuf[sIdx++] = '회'
            }
            subLen = sIdx

            invalidate()
        }

        private fun writeIntChars(buf: CharArray, startIdx: Int, value: Int): Int {
            var idx = startIdx
            val v = value.coerceIn(0, 999)
            if (v >= 100) {
                buf[idx++] = ('0'.code + (v / 100)).toChar()
            }
            if (v >= 10) {
                buf[idx++] = ('0'.code + ((v / 10) % 10)).toChar()
            }
            buf[idx++] = ('0'.code + (v % 10)).toChar()
            return idx
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            val pad = strokePx / 2f + 3f * d
            arcBounds.set(pad, pad, w - pad, h - pad)

            val cx = w / 2f
            val btnTop = h * 0.75f
            val btnBottom = btnTop + 26f * d
            val btnW = 56f * d
            val gap = 4f * d
            resetBtnRect.set(cx - btnW - gap, btnTop, cx - gap, btnBottom)
            settingsBtnRect.set(cx + gap, btnTop, cx + btnW + gap, btnBottom)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                val x = event.x
                val y = event.y
                // Expand hit box slightly for easy finger tap on bottom buttons
                val hitPad = 4f * d
                if (x >= resetBtnRect.left - hitPad && x <= resetBtnRect.right + hitPad &&
                    y >= resetBtnRect.top - hitPad && y <= resetBtnRect.bottom + hitPad
                ) {
                    resetTotalTimer()
                    return true
                }
                if (x >= settingsBtnRect.left - hitPad && x <= settingsBtnRect.right + hitPad &&
                    y >= settingsBtnRect.top - hitPad && y <= settingsBtnRect.bottom + hitPad
                ) {
                    openSettings()
                    return true
                }
                // Anywhere else on the watch screen triggers immediate ACTION_DOWN start/stop
                onMainCenterTouchDown()
                return true
            }
            return super.onTouchEvent(event)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f

            // Ring
            canvas.drawArc(arcBounds, 0f, 360f, false, trackPaint)
            if (sweepAngle > 0f) {
                canvas.drawArc(arcBounds, -90f, sweepAngle, false, progressPaint)
            }

            // Output Mode Status
            val outLabel = if (outputToPhone) {
                if (phoneConnected) "폰 출력 ●" else "폰 미연결 ○"
            } else {
                "워치 출력"
            }
            badgePaint.color = if (outputToPhone && !phoneConnected) {
                Color.parseColor("#FF8A65")
            } else {
                Color.parseColor("#00E676")
            }
            canvas.drawText(outLabel, cx, h * 0.21f, badgePaint)

            // Total Remaining Time
            if (totalEnabled) {
                canvas.drawText(totalBuf, 0, totalLen, cx, h * 0.31f, totalTimePaint)
            }

            // Hero Interval Countdown
            canvas.drawText(heroBuf, 0, heroLen, cx, h * 0.51f, heroPaint)

            // Sub Repetition Count
            canvas.drawText(subBuf, 0, subLen, cx, h * 0.60f, subPaint)

            // Hint
            val hintStr = when (mode) {
                MODE_RUNNING -> "터치 시 정지"
                MODE_TOTAL_DONE -> "총시간 완료 (리셋 터치)"
                else -> "터치 시작"
            }
            hintPaint.color = when (mode) {
                MODE_RUNNING -> Color.parseColor("#FF8A65")
                MODE_TOTAL_DONE -> Color.parseColor("#FF5252")
                else -> Color.parseColor("#00E676")
            }
            canvas.drawText(hintStr, cx, h * 0.69f, hintPaint)

            // Bottom Action Pills
            val cornerR = 13f * d
            canvas.drawRoundRect(resetBtnRect, cornerR, cornerR, btnBgPaint)
            canvas.drawRoundRect(settingsBtnRect, cornerR, cornerR, btnBgPaint)

            val btnTextY = resetBtnRect.centerY() + 4f * d
            canvas.drawText("총리셋", resetBtnRect.centerX(), btnTextY, btnTextPaint)
            canvas.drawText("⚙설정", settingsBtnRect.centerX(), btnTextY, btnTextPaint)
        }
    }

    companion object UiModes {
        const val MODE_IDLE = 0
        const val MODE_RUNNING = 1
        const val MODE_TOTAL_DONE = 2
    }
}
