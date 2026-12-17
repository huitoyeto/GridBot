package gridbot.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import gridbot.planner.Action
import gridbot.planner.Board
import gridbot.planner.GridPlanner
import gridbot.planner.PlanResult
import gridbot.planner.Pos
import gridbot.planner.StopReason
import gridbot.vision.ArrayPixels
import gridbot.vision.GameReader
import gridbot.vision.Layout
import gridbot.vision.PixelSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 접근성 서비스 하나로 전부 처리:
 *  - 화면 캡처: takeScreenshot (안드로이드 11+)
 *  - 탭 입력: dispatchGesture
 *  - 시작/정지 버튼: 접근성 오버레이 (별도 "다른 앱 위에 표시" 권한 불필요)
 */
class BotService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: BotService? = null
            private set

        /** 동작 후 연출이 끝나길 기다리는 시간 */
        private const val SETTLE_MS = 700L
        /** 같은 화면에서 같은 동작을 이만큼 반복하면 정지 (탭이 안 먹는 상황 방지) */
        private const val MAX_SAME = 3
    }

    private val main = Handler(Looper.getMainLooper())
    private val shotExecutor = Executors.newSingleThreadExecutor()
    private lateinit var wm: WindowManager

    private var overlay: View? = null
    private var button: TextView? = null
    private var statusText: TextView? = null

    @Volatile
    private var running = false
    private var worker: Thread? = null

    // ---------------- 수명 주기 ----------------

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        CrashLog.install(this)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        showOverlay()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        stopBot("중단됨")
    }

    override fun onDestroy() {
        running = false
        worker?.interrupt()
        removeOverlay()
        shotExecutor.shutdownNow()
        instance = null
        super.onDestroy()
    }

    // ---------------- 오버레이 (시작/정지 버튼) ----------------

    private fun showOverlay() {
        if (overlay != null) return
        val density = resources.displayMetrics.density
        val bounds = wm.currentWindowMetrics.bounds

        val btn = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding((16 * density).toInt(), (10 * density).toInt(), (16 * density).toInt(), (10 * density).toInt())
            setOnClickListener { toggle() }
        }
        val status = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            maxWidth = (bounds.width() * 0.45f).toInt()
            setPadding((8 * density).toInt(), (4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 8 * density
                setColor(Color.argb(160, 0, 0, 0))
            }
        }
        val close = TextView(this).apply {
            text = "✕ 끄기"
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding((10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12 * density
                setColor(Color.rgb(190, 60, 60))
            }
            setOnClickListener { onCloseTapped(this) }
        }
        // 모든 요소를 "내용 크기만큼"으로 고정 (기본값은 가로 전체로 늘어나므로 반드시 지정)
        fun wrap() = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.END }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            addView(close, wrap().apply { bottomMargin = (6 * density).toInt() })
            addView(btn, wrap())
            addView(status, wrap().apply { topMargin = (4 * density).toInt() })
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            // 게임 맵 위쪽 건물 배경 영역 (격자·숫자 인식 영역과 겹치지 않음)
            x = (bounds.width() * 0.07f).toInt()
            y = (bounds.height() * 0.12f).toInt()
        }

        wm.addView(box, lp)
        overlay = box
        button = btn
        statusText = status
        setUi(false, "대기 중")
    }

    private var closeArmed = false

    /** 실수로 누르는 걸 막기 위해 2초 안에 한 번 더 눌러야 꺼져요 */
    private fun onCloseTapped(v: TextView) {
        if (!closeArmed) {
            closeArmed = true
            v.text = "한 번 더 누르면 종료"
            main.postDelayed({
                closeArmed = false
                v.text = "✕ 끄기"
            }, 2000)
            return
        }
        running = false
        worker?.interrupt()
        removeOverlay()
        Toast.makeText(this, "그리드봇을 껐어요. 다시 쓰려면 접근성 설정에서 켜세요.", Toast.LENGTH_LONG).show()
        disableSelf()   // 접근성 서비스 끄기 → 버튼도 사라짐
    }

    private fun removeOverlay() {
        overlay?.let { runCatching { wm.removeView(it) } }
        overlay = null
    }

    private fun setUi(isRunning: Boolean, msg: String) {
        val density = resources.displayMetrics.density
        button?.apply {
            text = if (isRunning) "■ 정지" else "▶ 시작"
            background = GradientDrawable().apply {
                cornerRadius = 24 * density
                setColor(if (isRunning) Color.rgb(46, 160, 67) else Color.rgb(110, 110, 110))
            }
        }
        statusText?.text = msg
    }

    private fun postStatus(msg: String) = main.post { statusText?.text = msg }

    // ---------------- 시작 / 정지 ----------------

    private fun toggle() {
        if (running) stopBot("정지했어요") else startBot()
    }

    private fun startBot() {
        if (running) return
        running = true
        setUi(true, "시작")
        worker = Thread({ loop() }, "GridBotWorker").also { it.start() }
    }

    private fun stopBot(msg: String) {
        running = false
        main.post {
            setUi(false, msg)
            Toast.makeText(this, "그리드봇: $msg", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------- 실행 루프 ----------------

    private fun loop() {
        val planner = GridPlanner()
        val reader = GameReader()
        var lastKey: String? = null
        var sameCount = 0
        try {
            Thread.sleep(300)
            while (running) {
                val res = reader.readStable(
                    capture = { capture() ?: throw IllegalStateException("화면 캡처 실패") },
                    intervalMs = 400,
                    maxTries = 8
                )
                if (!running) return
                val board = res.board
                if (board == null) {
                    stopBot(res.error ?: "화면 인식 실패")
                    return
                }

                when (val plan = planner.plan(board)) {
                    is PlanResult.Stop -> {
                        stopBot(
                            when (plan.reason) {
                                StopReason.NO_STEPS -> "걸음수 0 → 정지"
                                StopReason.BLOCKED_NO_ITEMS -> "길이 막혔는데 아이템이 없어요 → 정지"
                            }
                        )
                        return
                    }
                    is PlanResult.Go -> {
                        val action = plan.actions.first()
                        val key = boardKey(board) + "|" + action
                        if (key == lastKey) sameCount++ else { sameCount = 0; lastKey = key }
                        if (sameCount >= MAX_SAME) {
                            stopBot("화면 변화가 없어 정지 (탭이 안 먹는 것 같아요)")
                            return
                        }
                        postStatus("걸음 ${board.stepsLeft} · 할퀴기 ${board.clawCount} · 볼 ${board.ballCount}\n${describe(action)}")
                        if (!running) return
                        perform(action, board)
                        Thread.sleep(SETTLE_MS)
                    }
                }
            }
        } catch (e: InterruptedException) {
            // 정지
        } catch (t: Throwable) {
            CrashLog.write(this, "실행 루프 오류", t)
            stopBot("오류: ${t.javaClass.simpleName} ${t.message ?: ""}")
        }
    }

    private fun boardKey(b: Board): String =
        "${b.player}/${b.obstacles.sortedBy { it.x * 10 + it.y }}/${b.pickups.toSortedMap(compareBy<Pos> { it.x * 10 + it.y })}/${b.stepsLeft}"

    private fun describe(a: Action): String = when (a) {
        is Action.Move -> "이동 ${a.dir}"
        is Action.Claw -> "할퀴기 → ${a.target.x + 1}열 ${a.target.y + 1}행"
        is Action.Ball -> "에너지볼"
    }

    private fun perform(a: Action, b: Board) {
        when (a) {
            is Action.Move -> {
                val t = Pos(b.player.x + a.dir.dx, b.player.y + a.dir.dy)
                val (fx, fy) = Layout.tileCenter(t.x, t.y)
                tap(fx, fy)
            }
            is Action.Claw -> {
                val (fx, fy) = Layout.tileCenter(a.target.x, a.target.y)
                tap(fx, fy)
            }
            is Action.Ball -> tap(Layout.BALL_BTN_X, Layout.BALL_BTN_Y)
        }
    }

    // ---------------- 화면 캡처 ----------------

    /** 작업 스레드에서 호출: 캡처가 끝날 때까지 기다림. 실패 시 null */
    private fun capture(): PixelSource? {
        repeat(3) {
            val shot = captureOnce()
            if (shot != null) return shot
            Thread.sleep(400) // 캡처 간격 제한(약 1/3초)에 걸렸을 수 있음
        }
        return null
    }

    private fun captureOnce(): PixelSource? {
        val latch = CountDownLatch(1)
        var out: PixelSource? = null
        takeScreenshot(Display.DEFAULT_DISPLAY, shotExecutor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                var full: Bitmap? = null
                var small: Bitmap? = null
                try {
                    val buffer = result.hardwareBuffer
                    val hw = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                    full = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    hw?.recycle()
                    buffer.close()
                    val f = full ?: return
                    // 메모리 절약: 절반 해상도로 줄여서 인식 (인식 결과는 원본과 동일함을 확인)
                    val w = f.width / 2
                    val h = f.height / 2
                    val s = Bitmap.createScaledBitmap(f, w, h, true)
                    small = s
                    val arr = pixelBuffer?.takeIf { it.size == w * h } ?: IntArray(w * h)
                    s.getPixels(arr, 0, w, 0, 0, w, h)
                    // 다음 캡처는 다른 배열을 쓰도록 교대로 사용 (readStable이 직전 결과와 비교하므로)
                    pixelBuffer = spareBuffer
                    spareBuffer = arr
                    out = ArrayPixels(w, h, arr)
                } catch (t: Throwable) {
                    CrashLog.write(this@BotService, "캡처 처리 중 오류", t)
                } finally {
                    if (small != null && small !== full) small.recycle()
                    full?.recycle()
                    latch.countDown()
                }
            }

            override fun onFailure(errorCode: Int) {
                latch.countDown()
            }
        })
        latch.await(3, TimeUnit.SECONDS)
        return out
    }

    @Volatile private var pixelBuffer: IntArray? = null
    @Volatile private var spareBuffer: IntArray? = null

    // ---------------- 탭 ----------------

    /** 화면 비율 좌표(0~1)로 탭. 작업 스레드에서 호출 */
    private fun tap(fx: Float, fy: Float): Boolean {
        val bounds = wm.currentWindowMetrics.bounds
        val path = Path().apply { moveTo(fx * bounds.width(), fy * bounds.height()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        val latch = CountDownLatch(1)
        var ok = false
        val sent = dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                ok = true
                latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                latch.countDown()
            }
        }, main)
        if (!sent) return false
        latch.await(2, TimeUnit.SECONDS)
        return ok
    }
}
