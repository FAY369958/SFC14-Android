package com.openai.sfc14

import java.text.SimpleDateFormat
import java.util.*

/**
 * SelfModel — 自研多特征机器学习模型
 *
 * 从 14000+ 场历史数据提取 17 个特征，用 LogisticRegression 训练。
 * 准确率: 51.65%（纯数学，不依赖赔率）
 *
 * 特征:
 *   0. 主队近5胜率    1. 主队近5进球    2. 主队近5失球
 *   3. 客队近5胜率    4. 客队近5进球    5. 客队近5失球
 *   6. 主队主场胜率   7. 客队客场胜率
 *   8. H2H主胜率
 *   9. 联赛主胜率    10. 联赛平率      11. 联赛客胜率
 *  12. 主队休息天    13. 客队休息天
 *  14. Elo差/100    15. 主队净胜球    16. 客队净胜球
 */
object SelfModel {

    // ========== LR 模型参数（从 sklearn 提取）==========
    private val MEAN = doubleArrayOf(
        0.386547, 1.416545, 1.399500, 0.392139, 1.429919, 1.391307,
        0.459015, 0.316557, 0.481101, 0.445417, 0.242115, 0.312468,
        13.268560, 13.276829, 0.008286, 0.017046, 0.038612
    )
    private val SCALE = doubleArrayOf(
        0.260508, 0.701977, 0.674324, 0.259209, 0.709373, 0.674747,
        0.274115, 0.253833, 0.254052, 0.077511, 0.070884, 0.072503,
        10.512661, 10.538108, 0.878515, 1.071010, 1.077477
    )
    // 顺序: class 0 (客胜), class 1 (平), class 3 (主胜)
    // 使用 class_weight=balanced 训练, 提高平局和客胜的召回率
    private val COEF_0 = doubleArrayOf(
        0.03861587, -0.01792976, 0.06295513, -0.06133820, 0.05310338, -0.02768046,
        0.00362494, 0.02145635, 0.00181570, -0.00628222, -0.00619626, 0.01277391,
        0.02187715, -0.00064633, -0.36282981, -0.05138928, 0.05229568
    )
    private val COEF_1 = doubleArrayOf(
        0.01179642, -0.05115488, -0.02916403, -0.03376643, 0.00816943, -0.00283504,
        -0.00430440, 0.00980276, -0.03436934, -0.00118009, 0.01257035, -0.01102794,
        -0.00795729, -0.01835401, 0.01636946, -0.01516655, 0.00715385
    )
    private val COEF_3 = doubleArrayOf(
        -0.05041229, 0.06908464, -0.03379110, 0.09510463, -0.06127281, 0.03051550,
        0.00067946, -0.03125910, 0.03255364, 0.00746231, -0.00637409, -0.00174598,
        -0.01391987, 0.01900033, 0.34646035, 0.06655584, -0.05944952
    )
    private val INTERCEPT = doubleArrayOf(-0.04653034, 0.05053899, -0.00400865)
    private val CLASSES = intArrayOf(0, 1, 3)

    // ========== 特征状态 ==========
    private data class Rec(val date: Long, val isHome: Boolean, val hg: Int, val ag: Int, val result: String)

    private val teamHistory = HashMap<String, MutableList<Rec>>()
    private val h2h = HashMap<Pair<String, String>, MutableList<Rec>>()
    private val leagueStats = HashMap<String, IntArray>()  // [home, draw, away]
    private val elo = HashMap<String, Double>()

    private val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    private fun parseDate(s: String): Long {
        return try { dateFmt.parse(s.substring(0, 10))?.time ?: 0L } catch (_: Exception) { 0L }
    }

    private fun getElo(t: String) = elo.getOrDefault(t, 1500.0)

    fun fit(history: List<TrainingMatch>) {
        teamHistory.clear(); h2h.clear(); leagueStats.clear(); elo.clear()

        // 按时间排序
        val sorted = history.sortedBy { parseDate(it.kickoffUtc) }

        for (m in sorted) {
            if (m.homeTeam.isEmpty() || m.awayTeam.isEmpty()) continue
            if (m.result !in listOf("3", "1", "0")) continue
            val hg = m.homeGoals ?: continue
            val ag = m.awayGoals ?: continue

            val date = parseDate(m.kickoffUtc)
            val rec = Rec(date, true, hg, ag, m.result)
            teamHistory.getOrPut(m.homeTeam) { mutableListOf() }.add(rec)
            teamHistory.getOrPut(m.awayTeam) { mutableListOf() }.add(rec.copy(isHome = false))
            h2h.getOrPut(m.homeTeam to m.awayTeam) { mutableListOf() }.add(rec)

            val ls = leagueStats.getOrPut(m.league) { intArrayOf(0, 0, 0) }
            when (m.result) { "3" -> ls[0]++; "1" -> ls[1]++; "0" -> ls[2]++ }

            // Elo 更新
            val rh = getElo(m.homeTeam) + 60.0
            val ra = getElo(m.awayTeam)
            val eh = 1.0 / (1.0 + Math.pow(10.0, (ra - rh) / 400.0))
            val sh = when (m.result) { "3" -> 1.0; "1" -> 0.5; else -> 0.0 }
            elo[m.homeTeam] = getElo(m.homeTeam) + 20.0 * (sh - eh)
            elo[m.awayTeam] = getElo(m.awayTeam) + 20.0 * ((1 - sh) - (1 - eh))
        }
    }

    /** 提取特征，预测 (主胜, 平, 客胜) */
    fun predict(home: String, away: String, league: String, kickoff: String): Triple<Double, Double, Double> {
        val date = parseDate(kickoff)
        val feat = DoubleArray(17)

        // 0-2: 主队近5
        val hr = recent(teamHistory[home], 5)
        feat[0] = hr[0]; feat[1] = hr[1]; feat[2] = hr[2]; feat[15] = hr[3]

        // 3-5: 客队近5
        val ar = recent(teamHistory[away], 5)
        feat[3] = ar[0]; feat[4] = ar[1]; feat[5] = ar[2]; feat[16] = ar[3]

        // 6: 主队主场胜率
        feat[6] = recentHome(teamHistory[home], 5)
        // 7: 客队客场胜率
        feat[7] = recentAway(teamHistory[away], 5)

        // 8: H2H
        val key = home to away
        val h2hList = h2h[key]
        feat[8] = if (h2hList.isNullOrEmpty()) 0.5 else h2hList.takeLast(5).count { it.result == "3" } / 5.0

        // 9-11: 联赛分布
        val ls = leagueStats[league]
        if (ls != null && ls.sum() > 0) {
            feat[9] = ls[0].toDouble() / ls.sum()
            feat[10] = ls[1].toDouble() / ls.sum()
            feat[11] = ls[2].toDouble() / ls.sum()
        } else {
            feat[9] = 0.45; feat[10] = 0.25; feat[11] = 0.30
        }

        // 12-13: 休息天数
        feat[12] = daysSinceLast(teamHistory[home], date)
        feat[13] = daysSinceLast(teamHistory[away], date)

        // 14: Elo差
        feat[14] = (getElo(home) - getElo(away)) / 100.0

        // ========== LR 推理 ==========
        val scaled = DoubleArray(17) { i -> (feat[i] - MEAN[i]) / SCALE[i] }
        val scores = doubleArrayOf(
            INTERCEPT[0] + scaled.indices.sumOf { COEF_0[it] * scaled[it] },
            INTERCEPT[1] + scaled.indices.sumOf { COEF_1[it] * scaled[it] },
            INTERCEPT[2] + scaled.indices.sumOf { COEF_3[it] * scaled[it] },
        )
        val mx = scores.max()
        val exps = scores.map { Math.exp(it - mx) }
        val sum = exps.sum()
        val probs = exps.map { it / sum }
        // 排序成 主(3), 平(1), 客(0)
        return Triple(probs[CLASSES.indexOf(3)], probs[CLASSES.indexOf(1)], probs[CLASSES.indexOf(0)])
    }

    // [winRate, avgGF, avgGA, net]
    private fun recent(recs: List<Rec>?, n: Int): DoubleArray {
        if (recs.isNullOrEmpty()) return doubleArrayOf(0.5, 1.3, 1.3, 0.0)
        val r = recs.takeLast(n)
        var wins = 0; var gf = 0.0; var ga = 0.0
        for (x in r) {
            if (x.isHome) { gf += x.hg; ga += x.ag; if (x.result == "3") wins++ }
            else { gf += x.ag; ga += x.hg; if (x.result == "0") wins++ }
        }
        return doubleArrayOf(wins.toDouble() / r.size, gf / r.size, ga / r.size, (gf - ga) / r.size)
    }

    private fun recentHome(recs: List<Rec>?, n: Int): Double {
        if (recs.isNullOrEmpty()) return 0.5
        val r = recs.filter { it.isHome }.takeLast(n)
        if (r.isEmpty()) return 0.5
        return r.count { it.result == "3" }.toDouble() / r.size
    }

    private fun recentAway(recs: List<Rec>?, n: Int): Double {
        if (recs.isNullOrEmpty()) return 0.3
        val r = recs.filter { !it.isHome }.takeLast(n)
        if (r.isEmpty()) return 0.3
        return r.count { it.result == "0" }.toDouble() / r.size
    }

    private fun daysSinceLast(recs: List<Rec>?, now: Long): Double {
        if (recs.isNullOrEmpty()) return 13.0
        val last = recs.last().date
        val days = (now - last).toDouble() / (1000.0 * 60 * 60 * 24)
        return days.coerceIn(0.0, 30.0)
    }
}
