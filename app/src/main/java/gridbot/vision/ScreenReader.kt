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
 *  - 플레이어: 1·2열 칸 중 "바닥 색이 아닌 픽셀"이 가장 많은 칸 (외형·색과 무관, findPlayer 참고).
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
    /** 5자리+쉼표까지 들어가도록 넓힘. 오른쪽 초록 타이머는 글자 색으로 걸러냄 */
    const val DIGIT_X1 = 0.4300f

    /** 에너지볼 버튼 중심 */
    const val BALL_BTN_X = 0.607f
    const val BALL_BTN_Y = 0.883f

    fun tileCenter(col: Int, row: Int): Pair<Float, Float> =
        ((COL_EDGES[col] + COL_EDGES[col + 1]) / 2f) to ((ROW_EDGES[row] + ROW_EDGES[row + 1]) / 2f)
}

class ScreenReader {

    class Result(val board: Board?, val error: String?)

    fun read(px: PixelSource): Result {
        // 1·2열 장애물을 먼저 알아야 플레이어 후보에서 뺄 수 있어요
        val obstacleFlag = Array(5) { c -> BooleanArray(5) { r -> isObstacle(px, c, r) } }
        val player = findPlayer(px, obstacleFlag)
            ?: return Result(null, "플레이어를 찾지 못했어요 (게임 화면이 아닐 수 있음)")
        val steps = readNumber(px, Layout.STEPS_ROW) ?: return Result(null, "걸음수를 읽지 못했어요")
        val claw = readNumber(px, Layout.CLAW_ROW) ?: return Result(null, "할퀴기 개수를 읽지 못했어요")
        val ball = readNumber(px, Layout.BALL_ROW) ?: return Result(null, "에너지볼 개수를 읽지 못했어요")

        val obstacles = HashSet<Pos>()
        val pickups = HashMap<Pos, PickupKind>()
        for (c in 0 until 5) for (r in 0 until 5) {
            val p = Pos(c, r)
            if (p == player) continue
            if (obstacleFlag[c][r]) { obstacles.add(p); continue }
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

    /**
     * 외형과 무관한 플레이어 찾기.
     * 바닥은 색상(hue) 186~212°의 진한 청록 한 가지뿐이라, "바닥 색이 아닌 픽셀"이 가장 많은 1·2열 칸이 플레이어예요.
     *  - 장애물 칸은 후보에서 제외
     *  - 아래 칸이 장애물이면, 그 피라미드 꼭대기가 걸친 아래쪽 45%는 세지 않음
     *  - 칸 중앙에만 몰려 있고 아이템 색으로 보이는 칸(칩·아이템)은 제외
     *    (캐릭터는 머리·발·팔이 칸 가장자리까지 퍼지므로 가장자리 비율로 구분)
     * 색 바꾼 외형 12종, 크기 50~80%, 옆 칸 아이템 조합 264가지로 시험해 전부 통과 (최소 2.8배 차이).
     * 1등과 2등의 차이가 1.5배 미만이면 확신이 없는 것으로 보고 멈춰요.
     */
    private fun findPlayer(px: PixelSource, obstacle: Array<BooleanArray>): Pos? {
        var best: Pos? = null
        var bestScore = 0f
        var second = 0f
        for (c in 0..1) for (r in 0 until 5) {
            if (obstacle[c][r]) continue
            val obsBelow = r + 1 < 5 && obstacle[c][r + 1]
            val (full, edge) = nonFloorScores(px, c, r, obsBelow)
            val isItem = edge < 0.05f && classifyPickup(px, c, r) != null
            val score = if (isItem) 0f else full
            if (score > bestScore) {
                second = bestScore; bestScore = score; best = Pos(c, r)
            } else if (score > second) {
                second = score
            }
        }
        if (bestScore < 0.04f) return null
        if (bestScore < second * 1.5f) return null
        return best
    }

    /** (칸 전체의 바닥 아닌 픽셀 비율, 중앙 원 바깥쪽만의 비율) */
    private fun nonFloorScores(px: PixelSource, c: Int, r: Int, obsBelow: Boolean): Pair<Float, Float> {
        val x0 = (Layout.COL_EDGES[c] * px.width).toInt()
        val x1 = (Layout.COL_EDGES[c + 1] * px.width).toInt()
        val y0 = (Layout.ROW_EDGES[r] * px.height).toInt()
        val y1 = (Layout.ROW_EDGES[r + 1] * px.height).toInt()
        val w = x1 - x0
        val h = y1 - y0
        val ax = x0 + (0.05f * w).toInt(); val bx = x0 + (0.95f * w).toInt()
        val ay = y0 + (0.05f * h).toInt(); val by = y0 + ((if (obsBelow) 0.55f else 0.95f) * h).toInt()
        val cx = (x0 + x1) / 2f
        val cy = (y0 + y1) / 2f
        val rad2 = (0.36f * w) * (0.36f * w)
        val stride = maxOf(1, px.width / 600)
        var n = 0; var hit = 0; var nOut = 0; var hitOut = 0
        var y = ay
        while (y < by) {
            var x = ax
            while (x < bx) {
                val v = px.rgb(x, y)
                val nf = !isFloor((v shr 16) and 0xFF, (v shr 8) and 0xFF, v and 0xFF)
                n++; if (nf) hit++
                val dx = x - cx; val dy = y - cy
                if (dx * dx + dy * dy > rad2) { nOut++; if (nf) hitOut++ }
                x += stride
            }
            y += stride
        }
        val full = if (n == 0) 0f else hit.toFloat() / n
        val edge = if (nOut == 0) 0f else hitOut.toFloat() / nOut
        return full to edge
    }

    /** 바닥 색: 색상 186~212°, 채도 0.40 이상 (스크린샷의 빈 칸 90만 픽셀 측정값 190~209°) */
    private fun isFloor(R: Int, G: Int, B: Int): Boolean {
        val mx = maxOf(R, G, B)
        val mn = minOf(R, G, B)
        val d = mx - mn
        if (mx == 0 || d * 100 < mx * 40) return false   // 채도 < 0.40
        val hue = when (mx) {
            R -> 60f * (((G - B).toFloat() / d + 6f) % 6f)
            G -> 60f * ((B - R).toFloat() / d + 2f)
            else -> 60f * ((R - G).toFloat() / d + 4f)
        }
        return hue in 186f..212f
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

    /**
     * 숫자 읽기 (최대 5자리, 99999까지).
     *  - 검은 글자를 열 단위로 잘라 한 글자씩 비교
     *  - 초록색이 섞인 글자(오른쪽 충전 타이머)를 만나면 거기서 멈춤
     *  - 다른 글자보다 키가 절반 남짓밖에 안 되는 표시(쉼표 등)는 건너뜀
     */
    private fun readNumber(px: PixelSource, row: Pair<Float, Float>): Int? {
        val x0 = (Layout.DIGIT_X0 * px.width).toInt()
        val x1 = minOf((Layout.DIGIT_X1 * px.width).toInt(), px.width)
        val y0 = (row.first * px.height).toInt()
        val y1 = (row.second * px.height).toInt()
        val w = x1 - x0
        val h = y1 - y0
        val dark = Array(h) { BooleanArray(w) }
        val colHas = BooleanArray(w)
        val colGreen = IntArray(w)
        for (y in 0 until h) for (x in 0 until w) {
            val v = px.rgb(x0 + x, y0 + y)
            val R = (v shr 16) and 0xFF; val G = (v shr 8) and 0xFF; val B = v and 0xFF
            val mx = maxOf(R, G, B)
            if (mx < 90) { dark[y][x] = true; colHas[x] = true }
            if (G > 150 && G > R + 50 && G > B + 50) colGreen[x]++
        }
        val minWidth = maxOf(2, px.width * 3 / 1189)

        // 1) 글자 덩어리(열 구간) 모으기 — 초록 글자(타이머)가 나오면 중단
        val segs = ArrayList<IntArray>()   // [시작, 끝, 높이]
        var start = -1
        for (x in 0..w) {
            val on = x < w && colHas[x]
            if (on && start < 0) start = x
            if (!on && start >= 0) {
                if (x - start >= minWidth) {
                    var green = 0
                    for (xx in start until x) green += colGreen[xx]
                    if (green * 20 > (x - start) * h) break     // 초록 픽셀 5% 이상 = 타이머
                    var top = -1; var bot = -1
                    for (y in 0 until h) {
                        var any = false
                        for (xx in start until x) if (dark[y][xx]) { any = true; break }
                        if (any) { if (top < 0) top = y; bot = y }
                    }
                    segs.add(intArrayOf(start, x, bot - top + 1))
                }
                start = -1
            }
        }
        if (segs.isEmpty()) return null

        // 2) 쉼표처럼 키 작은 표시는 빼고 숫자만 비교
        val tallest = segs.maxOf { it[2] }
        val sb = StringBuilder()
        for (sg in segs) {
            if (sg[2] * 10 < tallest * 6) continue
            sb.append(matchDigit(dark, sg[0], sg[1]) ?: return null)
        }
        if (sb.isEmpty() || sb.length > 5) return null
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
