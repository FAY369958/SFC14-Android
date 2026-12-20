package com.openai.sfc14

import java.time.Duration
import java.time.Instant
import java.util.Locale

/** A locally stored snapshot of one odds feed. */
data class OfflineCacheEntry(
    val issue: String,
    val savedAtUtc: String,
    val sourceName: String,
    val sourceUrl: String,
    val grade: TrustGrade,
    val payloadJson: String,
    val sha256: String
)

data class CacheDecision(
    val usable: Boolean,
    val reason: String,
    val ageMinutes: Long,
    val warnings: List<String>
)

/**
 * Offline cache integrity & freshness policy.
 *
 * A cached snapshot is usable for an offline prediction only when:
 *  - its SHA-256 matches the stored payload (tampering/truncation detected),
 *  - the grade is not D,
 *  - the cache is younger than [maxAgeMinutes],
 *  - the current time is still strictly before the earliest kickoff.
 *
 * Grade C is allowed but always carries a visible warning because the
 * capture time is not independently verifiable.
 */
object OfflineCache {

    const val DEFAULT_MAX_AGE_MINUTES = 1440L

    fun checksumFor(
        issue: String,
        savedAtUtc: String,
        sourceName: String,
        sourceUrl: String,
        grade: TrustGrade,
        payloadJson: String
    ): String = Hashing.sha256Hex(
        listOf(issue, savedAtUtc, sourceName, sourceUrl, grade.name, payloadJson)
            .joinToString("\u0000")
    )

    fun build(
        issue: String,
        savedAtUtc: String,
        sourceName: String,
        sourceUrl: String,
        grade: TrustGrade,
        payloadJson: String
    ): OfflineCacheEntry {
        require(issue.isNotBlank()) { "离线缓存必须记录期号" }
        require(savedAtUtc.endsWith("Z") && runCatching { Instant.parse(savedAtUtc) }.isSuccess) {
            "离线缓存保存时间必须是UTC"
        }
        require(sourceName.isNotBlank() && sourceUrl.startsWith("https://")) {
            "离线缓存必须记录HTTPS来源"
        }
        require(payloadJson.isNotBlank()) { "离线缓存内容不能为空" }
        return OfflineCacheEntry(
            issue, savedAtUtc, sourceName, sourceUrl, grade, payloadJson,
            checksumFor(issue, savedAtUtc, sourceName, sourceUrl, grade, payloadJson)
        )
    }

    fun verify(entry: OfflineCacheEntry): Boolean {
        if (entry.sha256.isBlank()) return false
        val recomputed = checksumFor(
            entry.issue, entry.savedAtUtc, entry.sourceName, entry.sourceUrl,
            entry.grade, entry.payloadJson
        )
        return recomputed.equals(entry.sha256, ignoreCase = true)
    }

    fun decide(
        entry: OfflineCacheEntry,
        nowUtc: String,
        earliestKickoffUtc: String,
        maxAgeMinutes: Long = DEFAULT_MAX_AGE_MINUTES
    ): CacheDecision {
        if (!verify(entry)) {
            return CacheDecision(false, "缓存完整性校验失败（SHA-256不匹配）", 0, emptyList())
        }
        if (entry.grade == TrustGrade.D) {
            return CacheDecision(false, "缓存可信等级为D，禁止用于预测", 0, emptyList())
        }
        val now = runCatching { Instant.parse(nowUtc) }.getOrNull()
            ?: return CacheDecision(false, "当前时间无法解析", 0, emptyList())
        val saved = runCatching { Instant.parse(entry.savedAtUtc) }.getOrNull()
            ?: return CacheDecision(false, "缓存保存时间无法解析", 0, emptyList())
        val kickoff = runCatching { Instant.parse(earliestKickoffUtc) }.getOrNull()
            ?: return CacheDecision(false, "开赛时间无法解析", 0, emptyList())

        val ageMinutes = Duration.between(saved, now).toMinutes().coerceAtLeast(0)
        val warnings = mutableListOf<String>()
        if (entry.grade == TrustGrade.C) {
            warnings += "缓存为C级数据（缺少独立可验证时间），仅可作参考"
        }
        if (now.isBefore(saved)) {
            warnings += "设备时间早于缓存保存时间，请检查系统时间"
        }
        if (!now.isBefore(kickoff)) {
            return CacheDecision(
                false, "已超过最早开赛时间（$earliestKickoffUtc），赛前缓存不可用于预测",
                ageMinutes, warnings
            )
        }
        if (ageMinutes > maxAgeMinutes) {
            return CacheDecision(
                false,
                "缓存已保存${ageMinutes}分钟，超过上限${maxAgeMinutes}分钟",
                ageMinutes, warnings
            )
        }
        return CacheDecision(true, "缓存可用（${ageMinutes}分钟前，等级${entry.grade.name}）", ageMinutes, warnings)
    }

    fun encode(entry: OfflineCacheEntry): String = MiniJson.stringify(
        MiniJson.obj(
            "issue" to MiniJson.str(entry.issue),
            "saved_at" to MiniJson.str(entry.savedAtUtc),
            "source_name" to MiniJson.str(entry.sourceName),
            "source_url" to MiniJson.str(entry.sourceUrl),
            "grade" to MiniJson.str(entry.grade.name),
            "payload" to MiniJson.str(entry.payloadJson),
            "sha256" to MiniJson.str(entry.sha256)
        )
    )

    fun decode(text: String): OfflineCacheEntry {
        val o = MiniJson.parse(text).asObject()
            ?: throw IllegalArgumentException("离线缓存根节点必须是对象")
        val issue = o.stringOrNull("issue")?.trim().orEmpty()
        val savedAt = o.stringOrNull("saved_at")?.trim().orEmpty()
        val sourceName = o.stringOrNull("source_name")?.trim().orEmpty()
        val sourceUrl = o.stringOrNull("source_url")?.trim().orEmpty()
        val gradeName = o.stringOrNull("grade")?.trim().orEmpty()
        val payload = o.stringOrNull("payload") ?: throw IllegalArgumentException("离线缓存缺少payload")
        val sha = o.stringOrNull("sha256")?.trim().orEmpty()
        require(issue.isNotBlank() && savedAt.isNotBlank() && sourceName.isNotBlank() && sourceUrl.isNotBlank()) {
            "离线缓存缺少必要字段"
        }
        val grade = runCatching { TrustGrade.valueOf(gradeName) }.getOrElse {
            throw IllegalArgumentException("离线缓存可信等级无效：$gradeName")
        }
        val entry = OfflineCacheEntry(issue, savedAt, sourceName, sourceUrl, grade, payload, sha)
        require(verify(entry)) { "离线缓存校验失败：SHA-256不匹配" }
        return entry
    }
}

data class OfflinePrediction(
    val usable: Boolean,
    val decision: CacheDecision?,
    val entry: OfflineCacheEntry?,
    val matches: List<MatchInput>,
    val meta: List<MatchMeta>,
    val schemes: List<Scheme>,
    val warnings: List<String>,
    val error: String?
)

/**
 * Runs a prediction purely from a cached feed. Nothing is fetched and no
 * missing row is invented: if the cache is unusable the result is an
 * explicit error.
 */
object OfflinePredictor {

    fun predict(
        entry: OfflineCacheEntry,
        nowUtc: String,
        maxAgeMinutes: Long = OfflineCache.DEFAULT_MAX_AGE_MINUTES
    ): OfflinePrediction {
        if (!OfflineCache.verify(entry)) {
            return failed(entry, "离线缓存完整性校验失败（SHA-256不匹配）")
        }
        val parsed = try {
            OddsFeedParser.parse(entry.payloadJson)
        } catch (e: Exception) {
            return failed(entry, "离线缓存内容解析失败：${e.message}")
        }
        if (!parsed.ok) {
            return failed(entry, "离线缓存中的赔率数据未通过校验：${parsed.errors.joinToString("；")}")
        }
        val kickoff = parsed.earliestKickoffUtc()
            ?: return failed(entry, "离线缓存缺少开赛时间")
        val decision = OfflineCache.decide(entry, nowUtc, kickoff, maxAgeMinutes)
        if (!decision.usable) {
            return OfflinePrediction(
                false, decision, entry, emptyList(), emptyList(), emptyList(),
                decision.warnings, decision.reason
            )
        }
        val matches = parsed.rows.sortedBy { it.matchNo }.map { row ->
            val (ph, pd, pa) = row.fairProbabilities()
            MatchInput(row.matchNo, row.home, row.away, ph, pd, pa)
        }
        if (matches.size != 14) {
            return failed(entry, "离线数据不是完整的14场")
        }
        val meta = parsed.rows.map { MatchMeta(it.matchNo, it.league.ifBlank { null }, it.kickoffUtc) }
        val schemes = try {
            SchemeEngine.build(matches, meta = meta)
        } catch (e: Exception) {
            return failed(entry, "离线方案生成失败：${e.message}")
        }
        val warnings = buildList {
            addAll(decision.warnings)
            addAll(parsed.warnings)
            add("本次为离线预测：未重新获取赔率，数据截至${entry.savedAtUtc}")
            add("赔率由1X2小数赔率经Shin去水得到，不含任何手工编造概率")
        }.distinct()
        return OfflinePrediction(true, decision, entry, matches, meta, schemes, warnings, null)
    }

    fun format(result: OfflinePrediction): String = buildString {
        appendLine("=== v0.9 离线预测 ===")
        if (!result.usable) {
            appendLine("状态：不可用")
            appendLine("原因：${result.error}")
            result.warnings.forEach { appendLine("提示：$it") }
            return@buildString
        }
        val entry = result.entry!!
        val decision = result.decision!!
        appendLine("状态：可用（离线）")
        appendLine("期号：${entry.issue}  来源：${entry.sourceName}  等级：${entry.grade.name}")
        appendLine("缓存时间：${entry.savedAtUtc}  缓存年龄：${decision.ageMinutes}分钟")
        appendLine("说明：${decision.reason}")
        appendLine()
        result.schemes.forEach { scheme ->
            appendLine("${scheme.title} ${scheme.costYuan}元（${scheme.combinations}注）")
            appendLine(
                "  单选：" + scheme.picks.joinToString(" ") {
                    String.format(Locale.US, "%02d=%s(%.1f%%)", it.matchNo, it.basePick, it.coveredProbability * 100)
                }
            )
            if (scheme.doubleMatches.isNotEmpty()) {
                appendLine("  双选场次：" + scheme.doubleMatches.joinToString("、") { "第${it}场" })
            }
            appendLine()
        }
        result.warnings.forEach { appendLine("提示：$it") }
        appendLine("未承诺必中；方案仅为赛前概率排序结果。")
    }

    private fun failed(entry: OfflineCacheEntry, message: String) = OfflinePrediction(
        usable = false,
        decision = null,
        entry = entry,
        matches = emptyList(),
        meta = emptyList(),
        schemes = emptyList(),
        warnings = emptyList(),
        error = message
    )
}
