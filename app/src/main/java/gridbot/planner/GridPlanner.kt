package gridbot.planner

import java.util.PriorityQueue

/*
 * 5x5 격자 미니맵 경로 계획 (화면 인식/탭 입력과 독립된 순수 로직)
 *
 * 좌표: "현재 화면" 기준. x = 0..4 (왼→오), y = 0..4 (위→아래).
 * 플레이어는 항상 x = 0 또는 1 (2열 고정, 왼쪽으로 한 번 물러났을 때만 1열).
 *
 * 규칙
 *  - 이동 1칸 = 걸음 1. 장애물 칸으로는 못 감.
 *  - 오른쪽으로 2열에서 한 칸 가면 화면이 밀려 왼쪽 열은 사라짐 (되돌아갈 수 없음).
 *  - 할퀴기: 상하좌우 인접 장애물 1개 제거 (걸음 소모 없음, 제자리).
 *  - 에너지볼: 같은 행 오른쪽 3칸의 장애물 제거 + 3칸 이동 + 지나는 칸의 수집물 획득 (걸음 소모 없음).
 *              1열·2열 모두에서 사용 가능, 사용 후에는 항상 2열에 서게 됨
 *              (2열에서 쓰면 화면 3칸, 1열에서 쓰면 2칸 밀림 = 거리 +3 / +2).
 *  - 칩은 필수, 나머지 수집물은 가는 길에 있으면 먹는 보너스.
 *
 * 사용법: 매 사이클마다 화면을 읽어 Board를 만들고 plan()을 호출,
 *         결과의 첫 번째 Action만 실행한 뒤 다시 캡처해서 재계획.
 */

data class Pos(val x: Int, val y: Int)

enum class Dir(val dx: Int, val dy: Int) {
    UP(0, -1), DOWN(0, 1), LEFT(-1, 0), RIGHT(1, 0)
}

enum class PickupKind { CHIP, FOOTPRINT, CLAW_ITEM, BALL_ITEM, OTHER }

class Board(
    val player: Pos,
    val obstacles: Set<Pos>,
    val pickups: Map<Pos, PickupKind>,
    val stepsLeft: Int,
    val clawCount: Int,
    val ballCount: Int
) {
    init {
        require(player.x in 0..1 && player.y in 0..4) { "플레이어 위치가 올바르지 않아요: $player" }
    }
}

sealed interface Action {
    data class Move(val dir: Dir) : Action
    /** target = 부술 장애물 칸 (현재 화면 좌표) */
    data class Claw(val target: Pos) : Action
    data object Ball : Action
}

enum class StopReason { NO_STEPS, BLOCKED_NO_ITEMS }

sealed interface PlanResult {
    /** actions[0]이 지금 실행할 동작. 나머지는 참고용(디버그). */
    data class Go(val actions: List<Action>, val totalCost: Int) : PlanResult
    data class Stop(val reason: StopReason) : PlanResult
}

/** 비용 단위: 이동 1칸 = 100. 숫자를 바꿔서 성향을 조절할 수 있어요. */
data class PlannerConfig(
    val stepCost: Int = 100,
    /** 할퀴기 1회 = 우회 8걸음과 같은 비용 */
    val clawPenalty: Int = 800,
    /** 에너지볼 1회 = 우회 12걸음과 같은 비용 */
    val ballPenalty: Int = 1200,
    /** 칩을 놓치면 매우 큰 손해 (사실상 필수) */
    val missedChipPenalty: Int = 10_000,
    /** 화면 오른쪽 끝(4열)까지 못 가는 계획에 주는 벌점 (막힘 상태에서 아이템을 쓰게 만듦) */
    val frontierPenalty: Int = 5_000,
    val bonusFootprint: Int = 350,
    val bonusClawItem: Int = 350,
    val bonusBallItem: Int = 350,
    /** 보라색 티켓 등 기타: 우회 없이 지나가는 길에 있을 때만 먹음 (1걸음 = 100보다 작게) */
    val bonusOther: Int = 50,
    val maxClawPerPlan: Int = 2,
    val maxBallPerPlan: Int = 1,
    val costLimit: Int = 9_000
)

class GridPlanner(private val cfg: PlannerConfig = PlannerConfig()) {

    companion object {
        const val W = 5
        const val H = 5
    }

    private class Node(val key: Long, val g: Int)
    private class Back(val prev: Long, val action: Action)

    // 상태 = x(3) y(3) viewCol(1) clawUsed(2) ballUsed(2) collected(16) broken(25) 비트
    private fun pack(x: Int, y: Int, vc: Int, cu: Int, bu: Int, col: Int, brk: Int): Long =
        x.toLong() or (y.toLong() shl 3) or (vc.toLong() shl 6) or
            (cu.toLong() shl 7) or (bu.toLong() shl 9) or
            (col.toLong() shl 11) or (brk.toLong() shl 27)

    private fun bonusOf(kind: PickupKind): Int = when (kind) {
        PickupKind.CHIP -> 0
        PickupKind.FOOTPRINT -> cfg.bonusFootprint
        PickupKind.CLAW_ITEM -> cfg.bonusClawItem
        PickupKind.BALL_ITEM -> cfg.bonusBallItem
        PickupKind.OTHER -> cfg.bonusOther
    }

    fun plan(board: Board): PlanResult {
        if (board.stepsLeft <= 0) return PlanResult.Stop(StopReason.NO_STEPS)

        // ---- 장애물 / 수집물 인덱싱 ----
        val obstacleIndex = IntArray(W * H) { -1 }
        board.obstacles
            .filter { it.x in 0 until W && it.y in 0 until H && it != board.player }
            .sortedWith(compareBy<Pos>({ it.x }, { it.y }))
            .forEachIndexed { i, p -> obstacleIndex[p.y * W + p.x] = i }

        val pickupBit = IntArray(W * H) { -1 }
        val bonus = IntArray(16)
        var chipMask = 0
        var maxBonus = 0
        board.pickups.toList()
            .filter { it.first.x in 0 until W && it.first.y in 0 until H && it.first != board.player }
            .sortedWith(compareBy<Pair<Pos, PickupKind>>({ it.first.x }, { it.first.y }))
            .take(16)
            .forEachIndexed { i, pair ->
                pickupBit[pair.first.y * W + pair.first.x] = i
                if (pair.second == PickupKind.CHIP) {
                    chipMask = chipMask or (1 shl i)
                } else {
                    bonus[i] = bonusOf(pair.second)
                    maxBonus += bonus[i]
                }
            }

        val clawLimit = minOf(board.clawCount, cfg.maxClawPerPlan, 3)
        val ballLimit = minOf(board.ballCount, cfg.maxBallPerPlan, 3)

        // ---- 균일비용 탐색 ----
        val dist = HashMap<Long, Int>()
        val back = HashMap<Long, Back>()
        val pq = PriorityQueue<Node>(16, compareBy<Node> { it.g })

        fun relax(from: Long, fromG: Int, to: Long, add: Int, action: Action) {
            val ng = fromG + add
            if (ng > cfg.costLimit) return
            val old = dist[to]
            if (old == null || ng < old) {
                dist[to] = ng
                back[to] = Back(from, action)
                pq.add(Node(to, ng))
            }
        }

        val startKey = pack(board.player.x, board.player.y, board.player.x, 0, 0, 0, 0)
        dist[startKey] = 0
        pq.add(Node(startKey, 0))

        var bestKey = startKey
        var bestTotal = Int.MAX_VALUE
        var bestG = 0

        while (pq.isNotEmpty()) {
            val node = pq.poll() ?: break
            val s = node.key
            val g = node.g
            if (g > (dist[s] ?: Int.MAX_VALUE)) continue
            if (g - maxBonus >= bestTotal) break

            val x = (s and 7L).toInt()
            val y = ((s shr 3) and 7L).toInt()
            val vc = ((s shr 6) and 1L).toInt()
            val cu = ((s shr 7) and 3L).toInt()
            val bu = ((s shr 9) and 3L).toInt()
            val col = ((s shr 11) and 0xFFFFL).toInt()
            val brk = ((s shr 27) and 0x1FFFFFFL).toInt()

            // 이 상태에서 계획을 끝낸다고 가정했을 때의 총비용
            var term = (W - 1 - x) * (cfg.stepCost + 1)
            if (x < W - 1) term += cfg.frontierPenalty
            term += Integer.bitCount(chipMask and col.inv()) * cfg.missedChipPenalty
            for (i in 0 until 16) {
                if (bonus[i] != 0 && ((col shr i) and 1) == 1) term -= bonus[i]
            }
            val total = g + term
            if (total < bestTotal || (total == bestTotal && g < bestG)) {
                bestTotal = total
                bestKey = s
                bestG = g
            }

            // 1) 이동
            for (d in Dir.values()) {
                val nx = x + d.dx
                val ny = y + d.dy
                if (ny !in 0 until H || nx !in 0 until W) continue
                if (d == Dir.LEFT && vc != 1) continue          // 1열에서는 더 못 감
                val oi = obstacleIndex[ny * W + nx]
                if (oi >= 0 && ((brk shr oi) and 1) == 0) continue // 장애물
                val nvc = when (d) {
                    Dir.LEFT -> 0
                    Dir.RIGHT -> 1
                    else -> vc
                }
                val pb = pickupBit[ny * W + nx]
                val ncol = if (pb >= 0) col or (1 shl pb) else col
                relax(s, g, pack(nx, ny, nvc, cu, bu, ncol, brk), cfg.stepCost, Action.Move(d))
            }

            // 2) 할퀴기: 인접 장애물 1개
            if (cu < clawLimit) {
                val leftBound = maxOf(x - vc, 0)
                for (d in Dir.values()) {
                    val nx = x + d.dx
                    val ny = y + d.dy
                    if (ny !in 0 until H || nx < leftBound || nx >= W) continue
                    val oi = obstacleIndex[ny * W + nx]
                    if (oi < 0 || ((brk shr oi) and 1) == 1) continue
                    relax(
                        s, g,
                        pack(x, y, vc, cu + 1, bu, col, brk or (1 shl oi)),
                        cfg.clawPenalty, Action.Claw(Pos(nx, ny))
                    )
                }
            }

            // 3) 에너지볼: 오른쪽 3칸 (1열·2열 어디서든, 화면 안에서 끝나는 경우만). 쓰고 나면 항상 2열.
            if (bu < ballLimit && x + 3 <= W - 1) {
                var nb = brk
                var nc = col
                for (k in 1..3) {
                    val idx = y * W + x + k
                    if (obstacleIndex[idx] >= 0) nb = nb or (1 shl obstacleIndex[idx])
                    if (pickupBit[idx] >= 0) nc = nc or (1 shl pickupBit[idx])
                }
                relax(
                    s, g,
                    pack(x + 3, y, 1, cu, bu + 1, nc, nb),
                    cfg.ballPenalty, Action.Ball
                )
            }
        }

        // ---- 경로 복원 ----
        val actions = ArrayList<Action>()
        var k = bestKey
        while (k != startKey) {
            val b = back[k] ?: break
            actions.add(b.action)
            k = b.prev
        }
        actions.reverse()

        return if (actions.isEmpty()) {
            PlanResult.Stop(StopReason.BLOCKED_NO_ITEMS)
        } else {
            PlanResult.Go(actions, bestTotal)
        }
    }
}
