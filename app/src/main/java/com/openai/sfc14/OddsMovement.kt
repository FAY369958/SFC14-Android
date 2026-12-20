package com.openai.sfc14

import java.time.Instant
import java.util.Locale
import kotlin.math.abs

/** One captured 1X2 odds observation. Times are ISO-8601 UTC. */
data class OddsPoint(
    val capturedUtc: String,
    val home: Double,
    val draw: Double,
    val away: Double
) {
    fun validate() {
        require(capturedUtc.endsWith("Z")) { "赔率采集时间必须是UTC" }
        require(runCatching { Instant.parse(capturedUtc) }.isSuccess) { "赔率采集时间无法解析" }
        require(listOf(home, draw, away).all { it.isFinite() && it > 1.0 }) {
            "赔率必须是大于1的有限小数赔率"
        }
    }

    fun fairProbabilities(): Triple<Double, Double, Double> {
        val p = ShinDevig.fairProbabilities(listOf(home, draw, away))
        return Triple(p[0], p[1], p[2])
    }
}

/**
 * Pre-kickoff line movement for one match.
 *
 * Only [preKickoffPoints] snapshots participate in the open/close
 * comparison. Any snapshot captured at or after kickoff is retained in
 * the count but explicitly excluded — post-match odds must never inform a
 * pre-match signal.
 */
data class OddsMovement(
    val matchNo: Int,
    val kickoffUtc: String,
    val openCapturedUtc: String?,
    val closeCapturedUtc: String?,
    val openOdds: Triple<Double, Double, Double>?,
    val closeOdds: Triple<Double, Double, Double>?,
    val openImplied: Triple<Double, Double, Double>?,
    val closeImplied: Triple<Double, Double, Double>?,
    val direction: String,
    val driftPct: Double,
    val impliedShift: Double,
    val volatility: Double,
    val preKickoffPoints: Int,
    val postKickoffPoints: Int,
    val steamMove: Boolean,
    val warnings: List<String>
) {
    fun directionName(): String = when (direction) {
        "3" -> "主胜"
        "1" -> "平局"
        "0" -> "客胜"
        else -> "无明显方向"
    }
}

object OddsMovementAnalyzer {

    /** Default implied-probability shift that counts as a steam move. */
    const val DEFAULT_STEAM_THRESHOLD = 0.02

    fun analyse(matchNo: Int, kickoffUtc: String, points: List<OddsPoint>): OddsMovement {
        val kickoff = runCatching { Instant.parse(kickoffUtc) }.getOrNull()
        val warnings = mutableListOf<String>()
        if (kickoff == null) warnings += "开赛时间无法解析，无法区分赛前/赛后快照"

        val parsed = mutableListOf<Pair<Instant, OddsPoint>>()
        var invalid = 0
        var postKickoff = 0
        points.forEach { p ->
            val t = runCatching { Instant.parse(p.capturedUtc) }.getOrNull()
            if (t == null) {
                invalid++
                return@forEach
            }
            if (kickoff != null && !t.isBefore(kickoff)) {
                postKickoff++
                return@forEach
            }
            if (!listOf(p.home, p.draw, p.away).all { it.isFinite() && it > 1.0 }) {
                invalid++
                return@forEach
            }
            parsed += t to p
        }
        if (invalid > 0) warnings += "已忽略${invalid}条时间或赔率无效的快照"
        if (postKickoff > 0) {
            warnings += "存在${postKickoff}条开赛后赔率快照，已排除在赛前变动分析之外"
        }

        val sorted = parsed.sortedBy { it.first }.map { it.second }
        if (sorted.size < 2) {
            if (sorted.isEmpty()) warnings += "没有可用的赛前赔率快照"
            warnings += "赛前赔率快照不足2条，无法计算变动"
            val only = sorted.firstOrNull()
            val implied = only?.let { runCatching { it.fairProbabilities() }.getOrNull() }
            return OddsMovement(
                matchNo, kickoffUtc, only?.capturedUtc, only?.capturedUtc,
                only?.let { Triple(it.home, it.draw, it.away) },
                only?.let { Triple(it.home, it.draw, it.away) },
                implied, implied,
                "NONE", 0.0, 0.0, 0.0,
                sorted.size, postKickoff, false, warnings
            )
        }

        val open = sorted.first()
        val close = sorted.last()
        val openImplied = open.fairProbabilities()
        val closeImplied = close.fairProbabilities()
        val openOdds = Triple(open.home, open.draw, open.away)
        val closeOdds = Triple(close.home, close.draw, close.away)

        val openList = listOf(openImplied.first, openImplied.second, openImplied.third)
        val closeList = listOf(closeImplied.first, closeImplied.second, closeImplied.third)
        val shifts = closeList.indices.map { closeList[it] - openList[it] }
        val index = shifts.indices.maxByOrNull { shifts[it] } ?: 0
        val codes = listOf("3", "1", "0")
        val direction = if (shifts[index] > 0.0) codes[index] else "NONE"
        val openOddsList = listOf(openOdds.first, openOdds.second, openOdds.third)
        val closeOddsList = listOf(closeOdds.first, closeOdds.second, closeOdds.third)
        val driftPct = if (direction == "NONE") 0.0
        else ((closeOddsList[index] - openOddsList[index]) / openOddsList[index]) * 100.0
        val impliedShift = if (direction == "NONE") 0.0 else shifts[index]
        val volatility = shifts.sumOf { abs(it) } / 3.0
        val steam = direction != "NONE" && impliedShift >= DEFAULT_STEAM_THRESHOLD &&
            driftPct < 0.0

        if (steam) warnings += "赔率向${codes[index]}方向明显收窄，可能为资金推动"
        return OddsMovement(
            matchNo = matchNo,
            kickoffUtc = kickoffUtc,
            openCapturedUtc = open.capturedUtc,
            closeCapturedUtc = close.capturedUtc,
            openOdds = openOdds,
            closeOdds = closeOdds,
            openImplied = openImplied,
            closeImplied = closeImplied,
            direction = direction,
            driftPct = driftPct,
            impliedShift = impliedShift,
            volatility = volatility,
            preKickoffPoints = sorted.size,
            postKickoffPoints = postKickoff,
            steamMove = steam,
            warnings = warnings
        )
    }

    fun steamMatches(movements: List<OddsMovement>, threshold: Double = DEFAULT_STEAM_THRESHOLD): List<Int> =
        movements.filter { it.steamMove && it.impliedShift >= threshold }.map { it.matchNo }

    fun formatLine(m: OddsMovement): String = String.format(
        Locale.US,
        "%02d场 快照%d条 方向=%s 隐含变化%+.4f 赔率漂移%+.1f%% 波动%.4f%s",
        m.matchNo, m.preKickoffPoints, m.directionName(),
        m.impliedShift, m.driftPct, m.volatility,
        if (m.steamMove) " [明显变动]" else ""
    )

    fun format(movements: List<OddsMovement>, issue: String? = null): String = buildString {
        appendLine("=== v0.9 赔率变动追踪 ===")
        if (issue != null) appendLine("期号：$issue")
        if (movements.isEmpty()) {
            appendLine("没有可分析的赔率历史。请先联网抓取赔率，或确认该期已保存多条快照。")
            return@buildString
        }
        movements.sortedBy { it.matchNo }.forEach { appendLine(formatLine(it)) }
        val steam = steamMatches(movements)
        appendLine()
        appendLine(
            if (steam.isEmpty()) "未发现达到阈值的明显赛前变动。"
            else "明显变动场次：${steam.joinToString("、") { "第${it}场" }}"
        )
        appendLine("说明：变动仅描述赔率向哪一侧收窄，不等于该赛果会发生；开赛后快照已全部剔除。")
        movements.flatMap { it.warnings }.distinct().forEach { appendLine("提示：$it") }
    }
}
