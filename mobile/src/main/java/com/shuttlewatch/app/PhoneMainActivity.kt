package com.shuttlewatch.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.gms.wearable.Wearable
import kotlin.math.roundToInt

class PhoneMainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var watchStatusText: TextView
    private lateinit var serviceStatusText: TextView

    private val statusPoller = object : Runnable {
        override fun run() {
            Wearable.getNodeClient(this@PhoneMainActivity).connectedNodes
                .addOnSuccessListener { nodes ->
                    if (nodes.isNotEmpty()) {
                        val names = nodes.joinToString(", ") { it.displayName }
                        watchStatusText.text = "워치 연결됨: $names"
                        watchStatusText.setTextColor(Color.parseColor("#00E676"))
                    } else {
                        watchStatusText.text = "워치 연결 대기 중 (갤럭시 웨어러블 연결 확인)"
                        watchStatusText.setTextColor(Color.parseColor("#FF8A65"))
                    }
                }
            serviceStatusText.text = "수신기 상태: ${PhoneAudioService.lastEventStatus}"
            handler.postDelayed(this, 2000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Volume keys control media audio directly
        volumeControlStream = AudioManager.STREAM_MUSIC

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        // Start Foreground Audio Service immediately for zero-latency readiness
        sendServiceAction(PhoneAudioService.ACTION_ARM)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#0B0F17"))
            setPadding(dp(24), dp(44), dp(24), dp(32))
        }

        val title = TextView(this).apply {
            text = "왕오달 핸드폰 알림음 수신기"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(title)

        val desc = TextView(this).apply {
            text = "워치 화면을 터치하면 핸드폰 스피커 또는
연결된 블루투스 이어폰에서 무지연으로 소리가 출력됩니다."
            setTextColor(Color.parseColor("#90A4AE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(22))
        }
        root.addView(desc)

        watchStatusText = TextView(this).apply {
            text = "워치 연결 확인 중..."
            setTextColor(Color.parseColor("#80D8FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(watchStatusText)

        serviceStatusText = TextView(this).apply {
            text = "수신기 상태: 준비 중"
            setTextColor(Color.parseColor("#FFD54F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(24))
        }
        root.addView(serviceStatusText)

        // Test Tone Buttons
        val testLabel = TextView(this).apply {
            text = "핸드폰 / 블루투스 이어폰 소리 테스트"
            setTextColor(Color.parseColor("#B0BEC5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(testLabel)

        val testRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(22))
        }
        listOf(
            "시작음" to "START",
            "구간종료음" to "END",
            "총시간종료음" to "TOTAL_END"
        ).forEach { (label, type) ->
            val btn = makeButton(label, Color.parseColor("#1E293B"), Color.WHITE) {
                val i = Intent(this, PhoneAudioService::class.java).apply {
                    action = PhoneAudioService.ACTION_TEST_TONE
                    putExtra(PhoneAudioService.EXTRA_TONE_TYPE, type)
                }
                startForegroundCompat(i)
            }
            testRow.addView(
                btn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(4); marginEnd = dp(4) }
            )
        }
        root.addView(testRow)

        val armBtn = makeButton("무지연 수신 대기 시작 (화면 꺼짐 유지)", Color.parseColor("#00695C"), Color.WHITE) {
            sendServiceAction(PhoneAudioService.ACTION_ARM)
        }
        root.addView(
            armBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        )

        val stopBtn = makeButton("수신 대기 종료 (운동 완료 후)", Color.parseColor("#37474F"), Color.WHITE) {
            val i = Intent(this, PhoneAudioService::class.java).apply {
                action = PhoneAudioService.ACTION_SHUTDOWN
            }
            startService(i)
            serviceStatusText.text = "수신기 상태: 서비스 중지됨"
        }
        root.addView(
            stopBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(statusPoller)
        handler.post(statusPoller)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(statusPoller)
    }

    private fun sendServiceAction(actionName: String) {
        val i = Intent(this, PhoneAudioService::class.java).apply {
            action = actionName
            putExtra(PhoneAudioService.EXTRA_KEEP_ALIVE, true)
        }
        startForegroundCompat(i)
    }

    private fun startForegroundCompat(intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun makeButton(textStr: String, bgColor: Int, textColor: Int, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = textStr
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(12), dp(14), dp(12))
            stateListAnimator = null
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(12).toFloat()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()
}
