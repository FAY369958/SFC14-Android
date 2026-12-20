package com.openai.sfc14

import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.time.Instant

/**
 * One pre-match 1X2 odds row delivered by a remote feed.
 *
 * All times are ISO-8601 UTC strings ending with 'Z'. The parser rejects
 * anything that cannot be verified, so downstream code never has to guess
 * whether a timestamp was real.
 */
data class RemoteOddsRow(
    val matchNo: Int,
    val league: String,
    val home: String,
    val away: String,
    val kickoffUtc: String,
    val homeOdds: Double,
    val drawOdds: Double,
    val awayOdds: Double
) {
    /** Shin de-vigged fair probabilities (home, draw, away). */
    fun fairProbabilities(): Triple<Double, Double, Double> {
        val p = ShinDevig.fairProbabilities(listOf(homeOdds, drawOdds, awayOdds))
        return Triple(p[0], p[1], p[2])
    }

    fun margin(): Double = ShinDevig.margin(listOf(homeOdds, drawOdds, awayOdds))
}

data class RemoteFeedMeta(
    val issue: String,
    val sourceName: String,
    val sourceUrl: String,
    val capturedUtc: String,
    val reportedChecksum: String? = null,
    val officialSource: Boolean = false
)

data class FeedParseResult(
    val ok: Boolean,
    val meta: RemoteFeedMeta?,
    val rows: List<RemoteOddsRow>,
    val grade: TrustGrade,
    val errors: List<String>,
    val warnings: List<String>,
    val rawSha256: String,
    /** Original response body, retained only for the offline cache. */
    val rawJson: String = ""
) {
    fun earliestKickoffUtc(): String? = rows.minByOrNull { it.kickoffUtc }?.kickoffUtc
}

/**
 * Strict parser for the v0.9 HTTPS odds feed format:
 *
 * ```json
 * {
 *   "issue": "2026xxx",
 *   "source_name": "示例来源",
 *   "source_url": "https://...",
 *   "captured_at": "2026-10-01T00:00:00Z",
 *   "checksum": "optional sha256 of the whole body",
 *   "matches": [
 *     { "match_no": 1, "league": "英超", "home_team": "A", "away_team": "B",
 *       "kickoff_at": "2026-10-03T12:00:00Z",
 *       "odds_home": 2.10, "odds_draw": 3.40, "odds_away": 3.30 }
 *   ]
 * }
 * ```
 *
 * A feed is only accepted when all 14 matches are present exactly once,
 * every row has positive decimal odds and a verifiable UTC kickoff time,
 * the capture time is strictly before every kickoff, and (when supplied)
 * the reported SHA-256 matches the raw body.
 */
object OddsFeedParser {

    private val officialHosts = listOf("lottery.gov.cn", "sporttery.cn")

    fun parse(jsonText: String): FeedParseResult {
        val rawSha = Hashing.sha256Hex(jsonText)
        val root = try {
            MiniJson.parse(jsonText).asObject()
                ?: return failure(rawSha, "JSON根节点必须是对象")
        } catch (e: Exception) {
            return failure(rawSha, "JSON解析失败：${e.message}")
        }

        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        val issue = root.stringOrNull("issue")?.trim().orEmpty()
        if (issue.isBlank()) errors += "缺少期号 issue"
        val sourceName = root.stringOrNull("source_name")?.trim().orEmpty()
        if (sourceName.isBlank()) errors += "缺少来源名称 source_name"
        val sourceUrl = root.stringOrNull("source_url")?.trim().orEmpty()
        if (sourceUrl.isBlank()) {
            errors += "缺少来源地址 source_url"
        } else if (!sourceUrl.startsWith("https://", ignoreCase = true) ||
            !runCatching { URI(sourceUrl) }.isSuccess
        ) {
            errors += "来源地址必须是合法HTTPS URL：$sourceUrl"
        }
        val capturedUtc = root.stringOrNull("captured_at")?.trim().orEmpty()
        if (capturedUtc.isBlank()) {
            errors += "缺少采集时间 captured_at"
        } else if (!capturedUtc.endsWith("Z")) {
            errors += "采集时间必须是UTC（以Z结尾）：$capturedUtc"
        } else if (runCatching { Instant.parse(capturedUtc) }.isFailure) {
            errors += "采集时间无法解析：$capturedUtc"
        }
        val reportedChecksum = root.stringOrNull("checksum")?.trim()?.takeIf { it.isNotEmpty() }
        if (reportedChecksum != null && !reportedChecksum.equals(rawSha, ignoreCase = true)) {
            errors += "上报SHA-256与原始内容不匹配（上报${reportedChecksum.take(12)}…，计算${rawSha.take(12)}…）"
        }

        val matchesNode = root["matches"].asArray()
        if (matchesNode == null) {
            errors += "缺少 matches 数组"
        }

        val rows = mutableListOf<RemoteOddsRow>()
        val seen = mutableSetOf<Int>()

        matchesNode?.forEachIndexed { index, node ->
            val o = node.asObject()
            if (o == null) {
                errors += "matches[$index] 不是对象"
                return@forEachIndexed
            }
            val matchNo = o.intOrNull("match_no")
            if (matchNo == null || matchNo !in 1..14) {
                errors += "matches[$index] 的 match_no 必须是1至14的整数"
                return@forEachIndexed
            }
            if (!seen.add(matchNo)) {
                errors += "match_no 重复：$matchNo"
                return@forEachIndexed
            }
            val home = (o.stringOrNull("home_team") ?: o.stringOrNull("home"))?.trim().orEmpty()
            val away = (o.stringOrNull("away_team") ?: o.stringOrNull("away"))?.trim().orEmpty()
            if (home.isBlank() || away.isBlank()) errors += "第${matchNo}场缺少主客队名称"
            val league = o.stringOrNull("league")?.trim().orEmpty()
            if (league.isBlank()) warnings += "第${matchNo}场未提供联赛名称"
            val kickoff = o.stringOrNull("kickoff_at")?.trim().orEmpty()
            if (kickoff.isBlank()) {
                errors += "第${matchNo}场缺少开赛时间 kickoff_at"
            } else if (!kickoff.endsWith("Z") || runCatching { Instant.parse(kickoff) }.isFailure) {
                errors += "第${matchNo}场开赛时间必须是可解析的UTC时间：$kickoff"
            }
            val oh = o.doubleOrNull("odds_home")
            val od = o.doubleOrNull("odds_draw")
            val oa = o.doubleOrNull("odds_away")
            if (oh == null || od == null || oa == null) {
                errors += "第${matchNo}场缺少主胜/平局/客胜赔率"
            } else if (!listOf(oh, od, oa).all { it.isFinite() && it > 1.0 }) {
                errors += "第${matchNo}场赔率必须是大于1的有限小数赔率"
            } else {
                rows += RemoteOddsRow(matchNo, league, home, away, kickoff, oh, od, oa)
            }
        }

        if (matchesNode != null && rows.size != 14) {
            errors += "必须包含完整的14场比赛，实际解析${rows.size}场"
        }
        val missing = (1..14).filter { it !in seen }
        if (missing.isNotEmpty()) errors += "缺少场次：${missing.joinToString(",")}"
        if (errors.isNotEmpty()) {
            return FeedParseResult(
                ok = false, meta = null, rows = rows.sortedBy { it.matchNo },
                grade = TrustGrade.D, errors = errors.distinct(),
                warnings = warnings.distinct(), rawSha256 = rawSha, rawJson = jsonText
            )
        }

        // At this point metadata and rows are structurally valid; audit timing.
        var grade = TrustGrade.A
        rows.forEach { row ->
            val (ph, pd, pa) = row.fairProbabilities()
            val audit = DataAuditor.auditRow(row.kickoffUtc, capturedUtc, Triple(ph, pd, pa))
            if (audit.grade.ordinal > grade.ordinal) grade = audit.grade
            audit.findings.filter { it.severity != AuditFinding.Severity.HARD_REJECT }.forEach {
                warnings += "第${row.matchNo}场 ${it.code}：${it.message}"
            }
            if (audit.findings.any { it.severity == AuditFinding.Severity.HARD_REJECT }) {
                errors += "第${row.matchNo}场审计拒绝：${audit.findings.first { it.severity == AuditFinding.Severity.HARD_REJECT }.message}"
            }
            val margin = row.margin()
            if (margin < -0.05 || margin > 0.35) {
                errors += "第${row.matchNo}场庄家抽水异常：${String.format(java.util.Locale.US, "%.2f", margin)}"
            } else if (margin > 0.15) {
                warnings += "第${row.matchNo}场抽水偏高：${String.format(java.util.Locale.US, "%.2f", margin)}"
                if (grade.ordinal < TrustGrade.C.ordinal) grade = TrustGrade.C
            }
        }

        val official = isOfficialSource(sourceUrl)
        if (!official) {
            warnings += "来源不是已知官方域名（非官方），可信等级最高为B"
            if (grade == TrustGrade.A) grade = TrustGrade.B
        }
        if (reportedChecksum == null) {
            warnings += "数据源未提供SHA-256，已自行计算原始内容哈希"
        }

        val meta = RemoteFeedMeta(issue, sourceName, sourceUrl, capturedUtc, reportedChecksum, official)
        val ok = errors.isEmpty() && rows.size == 14
        val finalGrade = if (!ok && grade != TrustGrade.D) TrustGrade.D else grade
        return FeedParseResult(
            ok = ok,
            meta = meta,
            rows = rows.sortedBy { it.matchNo },
            grade = finalGrade,
            errors = errors.distinct(),
            warnings = warnings.distinct(),
            rawSha256 = rawSha,
            rawJson = jsonText
        )
    }

    fun isOfficialSource(url: String): Boolean {
        val host = runCatching { URI(url).host }.getOrNull()?.lowercase() ?: return false
        return officialHosts.any { host == it || host.endsWith(".$it") }
    }

    fun format(result: FeedParseResult): String = buildString {
        appendLine("=== v0.9 联网赔率抓取结果 ===")
        if (!result.ok) {
            appendLine("状态：失败（未写入任何伪造数据）")
            result.errors.forEach { appendLine("错误：$it") }
            result.warnings.take(8).forEach { appendLine("提示：$it") }
            appendLine("原始内容SHA-256：${result.rawSha256}")
            return@buildString
        }
        val meta = result.meta!!
        appendLine("状态：成功")
        appendLine("期号：${meta.issue}")
        appendLine("来源：${meta.sourceName}")
        appendLine("地址：${meta.sourceUrl}")
        appendLine("采集时间：${meta.capturedUtc}")
        appendLine("可信等级：${result.grade.name}${if (meta.officialSource) "（官方域名）" else "（非官方域名）"}")
        appendLine("原始内容SHA-256：${result.rawSha256}")
        appendLine("场次数：${result.rows.size}")
        result.warnings.take(10).forEach { appendLine("提示：$it") }
    }

    private fun failure(rawSha: String, message: String) = FeedParseResult(
        ok = false, meta = null, rows = emptyList(), grade = TrustGrade.D,
        errors = listOf(message), warnings = emptyList(), rawSha256 = rawSha, rawJson = ""
    )
}

/** Raw outcome of one HTTPS request. Never contains invented data. */
data class FetchOutcome(
    val httpStatus: Int,
    val body: String?,
    val error: String?,
    val fetchedAtUtc: String,
    val bytes: Int
)

interface TextFetcher {
    fun get(url: String, timeoutMs: Int): FetchOutcome
}

/**
 * Real HTTPS transport. It never retries with fake content and returns
 * the concrete exception message on failure so the UI can show it.
 *
 * Environment proxies (HTTPS_PROXY / ALL_PROXY) are honoured because the
 * development sandbox reaches the internet through an egress proxy. On a
 * normal Android device those variables are absent and the platform
 * ProxySelector is used instead.
 */
class HttpUrlFetcher(
    private val honorEnvProxy: Boolean = true,
    private val userAgent: String = "SFC14/0.9.0 (Android)"
) : TextFetcher {

    override fun get(url: String, timeoutMs: Int): FetchOutcome {
        val startedAt = Instant.now()
        var conn: HttpURLConnection? = null
        return try {
            val uri = URI(url)
            require(uri.scheme.equals("https", ignoreCase = true)) { "仅允许HTTPS地址" }
            val proxy = if (honorEnvProxy) envProxy() else null
            val opened = if (proxy != null) uri.toURL().openConnection(proxy) else uri.toURL().openConnection()
            conn = opened as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Accept", "application/json, text/plain")
            conn.setRequestProperty("User-Agent", userAgent)
            val status = conn.responseCode
            val finished = Instant.now().toString()
            if (status !in 200..299) {
                return FetchOutcome(status, null, "HTTP $status ${conn.responseMessage ?: ""}".trim(), finished, 0)
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            require(bytes.size <= MAX_BODY_BYTES) { "响应超过${MAX_BODY_BYTES / 1024 / 1024}MB限制" }
            FetchOutcome(status, String(bytes, Charsets.UTF_8), null, finished, bytes.size)
        } catch (e: Exception) {
            val reason = when (e) {
                is IOException -> "网络错误：${e.message ?: e.javaClass.simpleName}"
                else -> e.message ?: e.javaClass.simpleName
            }
            FetchOutcome(0, null, reason, Instant.now().toString(), 0)
        } finally {
            conn?.disconnect()
        }
    }

    private fun envProxy(): Proxy? {
        val raw = listOf("HTTPS_PROXY", "https_proxy", "ALL_PROXY", "all_proxy")
            .firstNotNullOfOrNull { System.getenv(it)?.takeIf { v -> v.isNotBlank() } }
            ?: return null
        return try {
            val cleaned = raw.removePrefix("http://").removePrefix("https://")
            val hostPort = cleaned.substringBefore('/')
            val host = hostPort.substringBefore(':')
            val port = hostPort.substringAfter(':', "8080").toIntOrNull() ?: 8080
            Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val MAX_BODY_BYTES = 4 * 1024 * 1024
    }
}

data class RemotePullResult(
    val ok: Boolean,
    val url: String,
    val fetchedAtUtc: String,
    val httpStatus: Int,
    val bodyBytes: Int,
    val bodySha256: String?,
    val parse: FeedParseResult?,
    val error: String?
)

/**
 * Orchestrates a fetch + parse. The result is only [RemotePullResult.ok]
 * when the HTTP request succeeded AND the payload passed every validation.
 */
object RemoteFeedService {

    fun pull(fetcher: TextFetcher, url: String, timeoutMs: Int = 15000): RemotePullResult {
        if (!url.startsWith("https://", ignoreCase = true)) {
            return RemotePullResult(
                false, url, Instant.now().toString(), 0, 0, null, null,
                "拒绝非HTTPS地址"
            )
        }
        val outcome = fetcher.get(url, timeoutMs)
        if (outcome.error != null || outcome.body == null) {
            return RemotePullResult(
                false, url, outcome.fetchedAtUtc, outcome.httpStatus, outcome.bytes, null, null,
                outcome.error ?: "响应正文为空"
            )
        }
        if (outcome.httpStatus !in 200..299) {
            return RemotePullResult(
                false, url, outcome.fetchedAtUtc, outcome.httpStatus, outcome.bytes, null, null,
                "HTTP ${outcome.httpStatus}"
            )
        }
        val parse = OddsFeedParser.parse(outcome.body)
        val sha = parse.rawSha256
        return RemotePullResult(
            ok = parse.ok,
            url = url,
            fetchedAtUtc = outcome.fetchedAtUtc,
            httpStatus = outcome.httpStatus,
            bodyBytes = outcome.bytes,
            bodySha256 = sha,
            parse = parse,
            error = if (parse.ok) null else parse.errors.joinToString("；")
        )
    }
}
