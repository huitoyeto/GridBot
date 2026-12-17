package gridbot.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** 권한 안내 화면. 실제 조작은 게임 화면 위의 시작/정지 버튼으로 해요. */
class MainActivity : Activity() {

    private lateinit var state: TextView
    private lateinit var crash: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (20 * resources.displayMetrics.density).toInt()

        val title = TextView(this).apply {
            text = "그리드봇"
            textSize = 24f
            setTextColor(Color.BLACK)
        }
        val guide = TextView(this).apply {
            textSize = 15f
            setPadding(0, pad / 2, 0, pad / 2)
            text = """
                1. 아래 버튼으로 접근성 설정을 열어요.
                2. '설치된 앱'에서 '그리드봇'을 켜요.
                   (회색으로 막혀 있으면: 설정 > 애플리케이션 > 그리드봇 > 오른쪽 위 ⋮ > '제한된 설정 허용' 후 다시 시도)
                3. 게임의 격자 미니맵 화면을 열어요.
                4. 오른쪽 위에 생긴 '▶ 시작' 버튼을 누르면 자동 진행, 다시 누르면 정지해요.

                걸음수가 0이 되거나, 길이 막혔는데 아이템이 없거나, 게임 화면이 아니면 자동으로 멈춰요.
            """.trimIndent()
        }
        state = TextView(this).apply {
            textSize = 16f
            setPadding(0, pad / 2, 0, pad / 2)
        }
        val open = Button(this).apply {
            text = "접근성 설정 열기"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }

        crash = TextView(this).apply {
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(0, pad, 0, 0)
        }
        val clear = Button(this).apply {
            text = "오류 기록 지우기"
            setOnClickListener { CrashLog.clear(this@MainActivity); onResume() }
        }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            setPadding(pad, pad, pad, pad)
            addView(title)
            addView(guide)
            addView(state)
            addView(open)
            addView(crash)
            addView(clear)
        })
    }

    override fun onResume() {
        super.onResume()
        val on = BotService.instance != null
        state.text = if (on) "✅ 접근성 서비스 켜짐 — 게임 화면으로 가세요" else "⛔ 접근성 서비스 꺼짐"
        state.setTextColor(if (on) Color.rgb(46, 140, 60) else Color.rgb(200, 50, 50))
        val log = CrashLog.read(this)
        crash.text = if (log == null) "오류 기록 없음" else "⚠ 마지막 오류 기록 (이 화면을 캡처해서 보내주세요)\n\n$log"
        crash.setTextColor(if (log == null) Color.GRAY else Color.rgb(180, 40, 40))
    }
}
