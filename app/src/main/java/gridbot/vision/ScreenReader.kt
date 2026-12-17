package gridbot.vision

import gridbot.planner.Board
import gridbot.planner.PickupKind
import gridbot.planner.Pos

/*
 * 화면 캡처 → Board 변환 (2단계: 화면 인식)
 *
 * 모든 위치는 화면 비율(0.0~1.0)로 정의돼 있어 해상도와 무관해요.
 * 기준: 세로 화면, 게임 패널이 화면 전체 폭을 쓰는 레이아웃 (사용자 스크린샷 1440x3120 기준).
 *
 * 인식 규칙 (스크린샷 12장 손라벨과 100% 일치 확인, 숫자 42개 100% 일치)
 *  - 플레이어: 1·2열 칸 중 "무채색(회색/흰/검정) 픽셀"이 가장 많은 칸. 바닥이 파랑이라 캐릭터만 무채색.
 *  - 장애물: 칸의 위쪽~가운데 띠(15~55%)가 피라미드 보라색으로 80% 이상 채워짐.
 *            → 아래 피라미드 꼭대기가 걸친 칸, 맨 아래 벽 장식에 속지 않음.
 *  - 수집물: 칸 중앙(25~75%) 색 비율. 주황=칩, 초록=에너지볼, 노랑=할퀴기,
 *            분홍(R 높음)=발자국, 분홍(R 낮음, 보라 티켓)=기타.
 *            노란 이동 방향 화살표(작음)는 임계값 아래라 무시됨.
 *  - 숫자: 하단 아이템 칸의 검은 글자를 열 단위로 잘라 10x14 템플릿과 비교.
 *
 * 주의: 칩을 먹을 때 날아가는 연출 칩은 칸 위에 잠깐 겹쳐 보여 칩으로 오인될 수 있어요.
 *       → GameReader.readStable()이 일정 간격으로 두 번 읽어 결과가 같을 때만 반환해요.
 */

/** 안드로이드 Bitmap 없이도 테스트할 수 있도록 픽셀 접근을 추상화 */
interface PixelSource {
    val width: Int
    val height: Int
    /** 0xRRGGBB */
    fun rgb(x: Int, y: Int): Int
}

/** 캡처한 화면을 IntArray(ARGB)로 들고 있는 구현 (Bitmap.getPixels 결과) */
class ArrayPixels(
    override val width: Int,
    override val height: Int,
    private val argb: IntArray
) : PixelSource {
    override fun rgb(x: Int, y: Int): Int = argb[y * width + x] and 0xFFFFFF
}

object Layout {
    /** 5열 경계 (x 비율) */
    val COL_EDGES = floatArrayOf(0.0547f, 0.2229f, 0.3970f, 0.5744f, 0.7511f, 0.9294f)
    /** 5행 경계 (y 비율) */
    val ROW_EDGES = floatArrayOf(0.3028f, 0.3688f, 0.4367f, 0.5047f, 0.5707f, 0.6366f)

    /** 숫자 읽기 영역 (y 시작, y 끝) */
    val STEPS_ROW = 0.7861f to 0.8075f
    val CLAW_ROW = 0.8269f to 0.8482f
    val BALL_ROW = 0.8676f to 0.8890f
    const val DIGIT_X0 = 0.1724f
    const val DIGIT_X1 = 0.3112f

    /** 에너지볼 버튼 중심 */
    const val BALL_BTN_X = 0.607f
    const val BALL_BTN_Y = 0.883f

    fun tileCenter(col: Int, row: Int): Pair<Float, Float> =
        ((COL_EDGES[col] + COL_EDGES[col + 1]) / 2f) to ((ROW_EDGES[row] + ROW_EDGES[row + 1]) / 2f)
}

class ScreenReader {

    class Result(val board: Board?, val error: String?)

    fun read(px: PixelSource): Result {
        val player = findPlayer(px) ?: return Result(null, "플레이어를 찾지 못했어요 (게임 화면이 아닐 수 있음)")
        val steps = readNumber(px, Layout.STEPS_ROW) ?: return Result(null, "걸음수를 읽지 못했어요")
        val claw = readNumber(px, Layout.CLAW_ROW) ?: return Result(null, "할퀴기 개수를 읽지 못했어요")
        val ball = readNumber(px, Layout.BALL_ROW) ?: return Result(null, "에너지볼 개수를 읽지 못했어요")

        val obstacles = HashSet<Pos>()
        val pickups = HashMap<Pos, PickupKind>()
        for (c in 0 until 5) for (r in 0 until 5) {
            val p = Pos(c, r)
            if (p == player) continue
            if (isObstacle(px, c, r)) { obstacles.add(p); continue }
            classifyPickup(px, c, r)?.let { pickups[p] = it }
        }
        return Result(Board(player, obstacles, pickups, steps, claw, ball), null)
    }

    // ---------------- 칸 영역 ----------------

    private inline fun forEachIn(
        px: PixelSource, c: Int, r: Int,
        fy0: Float, fy1: Float, fx0: Float, fx1: Float,
        block: (Int, Int, Int) -> Unit
    ): Int {
        val x0 = (Layout.COL_EDGES[c] * px.width).toInt()
        val x1 = (Layout.COL_EDGES[c + 1] * px.width).toInt()
        val y0 = (Layout.ROW_EDGES[r] * px.height).toInt()
        val y1 = (Layout.ROW_EDGES[r + 1] * px.height).toInt()
        val w = x1 - x0
        val h = y1 - y0
        val ax = x0 + (fx0 * w).toInt(); val bx = x0 + (fx1 * w).toInt()
        val ay = y0 + (fy0 * h).toInt(); val by = y0 + (fy1 * h).toInt()
        val stride = maxOf(1, px.width / 600)   // 고해상도에서는 건너뛰며 샘플링
        var n = 0
        var y = ay
        while (y < by) {
            var x = ax
            while (x < bx) {
                val v = px.rgb(x, y)
                block((v shr 16) and 0xFF, (v shr 8) and 0xFF, v and 0xFF)
                n++
                x += stride
            }
            y += stride
        }
        return n
    }

    private fun findPlayer(px: PixelSource): Pos? {
        var best: Pos? = null
        var bestFrac = 0f
        for (c in 0..1) for (r in 0 until 5) {
            var hit = 0
            val n = forEachIn(px, c, r, 0f, 1f, 0f, 1f) { R, G, B ->
                val mx = maxOf(R, G, B); val mn = minOf(R, G, B)
                if (mx - mn < 30 && mx > 20) hit++
            }
            val f = hit.toFloat() / n
            if (f > bestFrac) { bestFrac = f; best = Pos(c, r) }
        }
        return if (bestFrac >= 0.12f) best else null
    }

    private fun isObstacle(px: PixelSource, c: Int, r: Int): Boolean {
        var hit = 0
        val n = forEachIn(px, c, r, 0.15f, 0.55f, 0.2f, 0.8f) { R, G, B ->
            if (R in 40..200 && B >= R + 20 && B >= G + 5 && B >= 80) hit++
        }
        return hit.toFloat() / n > 0.8f
    }

    private fun classifyPickup(px: PixelSource, c: Int, r: Int): PickupKind? {
        var orange = 0; var yellow = 0; var green = 0; var pink = 0
        val pinkR = IntArray(256)
        val n = forEachIn(px, c, r, 0.25f, 0.75f, 0.25f, 0.75f) { R, G, B ->
            if (R > 215 && G in 91..184 && B < 90) orange++
            if (R > 215 && G >= 185 && B < 110) yellow++
            if (G > 170 && R < 200 && B < 140 && G > R + 20) green++
            if (R > 180 && G < 160 && B > 150) { pink++; pinkR[R]++ }
        }
        val f = 1f / n
        return when {
            orange * f > 0.11f -> PickupKind.CHIP
            green * f > 0.11f -> PickupKind.BALL_ITEM
            yellow * f > 0.078f -> PickupKind.CLAW_ITEM
            pink * f > 0.11f -> if (median(pinkR, pink) >= 228) PickupKind.FOOTPRINT else PickupKind.OTHER
            else -> null
        }
    }

    private fun median(hist: IntArray, total: Int): Int {
        var acc = 0
        for (i in hist.indices) { acc += hist[i]; if (acc * 2 >= total) return i }
        return 0
    }

    // ---------------- 숫자 읽기 ----------------

    private fun readNumber(px: PixelSource, row: Pair<Float, Float>): Int? {
        val x0 = (Layout.DIGIT_X0 * px.width).toInt()
        val x1 = (Layout.DIGIT_X1 * px.width).toInt()
        val y0 = (row.first * px.height).toInt()
        val y1 = (row.second * px.height).toInt()
        val w = x1 - x0
        val h = y1 - y0
        val dark = Array(h) { BooleanArray(w) }
        val colHas = BooleanArray(w)
        for (y in 0 until h) for (x in 0 until w) {
            val v = px.rgb(x0 + x, y0 + y)
            val mx = maxOf((v shr 16) and 0xFF, (v shr 8) and 0xFF, v and 0xFF)
            if (mx < 90) { dark[y][x] = true; colHas[x] = true }
        }
        val minWidth = maxOf(2, px.width * 3 / 1189)
        val sb = StringBuilder()
        var start = -1
        for (x in 0..w) {
            val on = x < w && colHas[x]
            if (on && start < 0) start = x
            if (!on && start >= 0) {
                if (x - start >= minWidth) sb.append(matchDigit(dark, start, x) ?: return null)
                start = -1
            }
        }
        if (sb.isEmpty() || sb.length > 3) return null
        return sb.toString().toInt()
    }

    private fun matchDigit(dark: Array<BooleanArray>, xa: Int, xb: Int): Char? {
        var top = -1; var bot = -1
        for (y in dark.indices) {
            var any = false
            for (x in xa until xb) if (dark[y][x]) { any = true; break }
            if (any) { if (top < 0) top = y; bot = y }
        }
        if (top < 0) return null
        val gh = bot - top + 1
        val gw = xb - xa
        val norm = IntArray(GW * GH)
        for (j in 0 until GH) for (i in 0 until GW) {
            val ya = j * gh / GH; val yb = maxOf(ya + 1, (j + 1) * gh / GH)
            val xs = i * gw / GW; val xe = maxOf(xs + 1, (i + 1) * gw / GW)
            var on = 0; var tot = 0
            for (y in ya until yb) for (x in xs until xe) { tot++; if (dark[top + y][xa + x]) on++ }
            norm[j * GW + i] = if (on * 2 >= tot) 1 else 0
        }
        var bestCh: Char? = null
        var bestDiff = Int.MAX_VALUE
        for ((ch, t) in TEMPLATES) {
            var d = 0
            for (k in norm.indices) if (norm[k] != t[k]) d++
            if (d < bestDiff) { bestDiff = d; bestCh = ch }
        }
        return if (bestDiff <= GW * GH / 4) bestCh else null
    }

    companion object {
        private const val GW = 10
        private const val GH = 14
        private val TEMPLATES: Map<Char, IntArray> = mapOf(
            '0' to "00111110000111111100011100111011100001111110000111111000011111100001111110000111111000011111100001111110000111011000111001111111100011111100",
            '1' to "00001100000001111000011111100011111110001100111000000011100000001110000000111000000011100000001110000000111000000011100001111111111111111111",
            '2' to "00011110000111111110111000111100000001110000000111000000011100000011100000011100000011100000011100000011100000011111111011111111111111111111",
            '3' to "01111111001111111110110000111000000001110000001110000001110000111111000011111110000000111100000001110000000111111000111111111111100111111000",
            '4' to "00000111000000011100000011110000001111000001101100001100110000100011000110001100111000110011111111111111111111000000110000000011000000001100",
            '5' to "01111111100111111110011000000001100000000110000000011111100001111111100000011110000000011100000001110000000111111001111111111111100011111100",
            '6' to "00001111100011111110011110000001110000001110000000111011110011111111101110000111111000011111100001111110000111011100111101111111100001111000",
            '7' to "11111111111111111111000000111100000011100000011100000001110000001110000000111000000111000000011100000001100000001110000000111000000011100000",
            '8' to "00111111000111111110111000111111100001111110000110011110111000111111000011111110111000111111100001111110000111111000011101111111100011111100",
            '9' to "00111111000111111110111000111011100001111110000111111000011111100011110111111111000000011100000001110000001110010011110001111110000111110000"
        ).mapValues { (_, s) -> IntArray(s.length) { s[it] - '0' } }
    }
}

/**
 * 연출 중 오인을 막는 안정화 읽기.
 * capture()는 매번 새 화면을 캡처해 돌려주는 함수 (MediaProjection 쪽에서 제공).
 */
class GameReader(private val reader: ScreenReader = ScreenReader()) {
    fun readStable(
        capture: () -> PixelSource,
        intervalMs: Long = 250,
        maxTries: Int = 8
    ): ScreenReader.Result {
        var prev = reader.read(capture())
        repeat(maxTries) {
            Thread.sleep(intervalMs)
            val cur = reader.read(capture())
            if (cur.board != null && prev.board != null && sameBoard(cur.board, prev.board)) return cur
            prev = cur
        }
        return ScreenReader.Result(null, prev.error ?: "화면이 안정되지 않았어요 (연출이 계속되는 중)")
    }

    private fun sameBoard(a: Board, b: Board) =
        a.player == b.player && a.obstacles == b.obstacles && a.pickups == b.pickups &&
            a.stepsLeft == b.stepsLeft && a.clawCount == b.clawCount && a.ballCount == b.ballCount
}
