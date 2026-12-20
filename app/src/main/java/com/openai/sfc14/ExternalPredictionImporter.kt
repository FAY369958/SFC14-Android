package com.openai.sfc14

import java.time.Instant

/**
 * Canonical single-row forecast as imported from an external source.
 *
 * Every field here is validated in [ExternalPredictionImporter.importCsv] or
 * [ExternalPredictionImporter.importJson] and then run through the
 * [DataAuditor] before anything is persisted.
 */
data class ImportedForecastRow(
    val sourceRowIndex: Int,          // 1-based in the file for error messages
    val issue: String,
    val matchNo: Int,                 // 1..14
    val league: String?,
    val homeTeam: String,
    val awayTeam: String,
    val kickoffAt: String,            // ISO-8601 UTC, REQUIRED for audit
    val capturedAt: String,           // ISO-8601 UTC, REQUIRED for audit
    val pHome: Double,
    val pDraw: Double,
    val pAway: Double,
    val marketHome: Double? = null,   // optional market odds (1X2)
    val marketDraw: Double? = null,
    val marketAway: Double? = null,
    val expectedSHA256: String? = null,
    val actual: String? = null        // only present in historical imports
)

data class ImportRowResult(
    val row: ImportedForecastRow,
    val audit: AuditResult
)

data class ImportBatchResult(
    val issue: String,
    val sourceName: String,
    val sourceUrl: String,
    val freezeAt: String,
    val sha256: String,           // file payload SHA-256
    val versionSha256: String,     // 14-row snapshot SHA-256 (for persisted version)
    val grade: TrustGrade,
    val findingsJson: String,
    val rows: List<ImportRowResult>,
    val rowsImported: Int,
    val rowsRejected: Int,
    val okForBacktest: Boolean
) {
    val issueCoverage: Map<Int, TrustGrade>
        get() = rows.associate { it.row.matchNo to it.audit.grade }
}

/**
 * External prediction importer.
 *
 * Supported formats:
 *   CSV  — RFC-4180 via [CsvParser]; expected header below.
 *   JSON — top-level object { metadata: {...}, rows: [ {...}, ... ] }.
 *
 * The file itself must carry:
 *   - a freeze timestamp (`freeze_at`), ISO-8601 UTC, describing when the
 *     external organisation released/locked the forecast
 *   - a SHA-256 of the file payload, OR we compute one ourselves
 *
 * Every row must carry both a kickoff time and its own capture time. We
 * compare each row individually against its kickoff; any row where
 * captured_at >= kickoff_at is HARD_REJECTed.
 */
object ExternalPredictionImporter {

    // ----- expected CSV header -----
    // Any permutation is fine — we look up columns by name.
    private val requiredColumns = setOf(
        "issue", "match_no", "home_team", "away_team",
        "kickoff_at", "captured_at", "p_home", "p_draw", "p_away"
    )
    private val optionalColumns = setOf(
        "league", "market_home", "market_draw", "market_away",
        "sha256", "actual"
    )

    // ==================== CSV ====================

    fun importCsv(
        rawText: String,
        sourceName: String,
        sourceUrl: String
    ): ImportBatchResult {
        val lines = rawText.split("\n").map { it.trim().removeSuffix("\r") }
        require(lines.size >= 2) { "CSV必须包含表头和至少一行数据" }

        val header = CsvParser.parseLine(lines.first())
            .map { it.trim().lowercase() }
        require(requiredColumns.all { it in header }) {
            val missing = requiredColumns.filter { it !in header }
            "CSV缺少必需列：${missing.joinToString(",")}"
        }
        val colIndex = header.withIndex().associate { it.value to it.index }

        val dataLines = lines.drop(1).filter { it.isNotBlank() }
        val rawRows = dataLines.mapIndexed { idx, line ->
            parseCsvRow(line, colIndex, idx + 2) // +2: 1-based + header row
        }
        return finalise(rawRows, sourceName, sourceUrl, rawText.toByteArray(Charsets.UTF_8))
    }

    private fun parseCsvRow(
        line: String,
        colIndex: Map<String, Int>,
        sourceRowIndex: Int
    ): ImportedForecastRow {
        val c = CsvParser.parseLine(line)
        fun col(name: String): String {
            val idx = colIndex[name] ?: return ""
            return c.getOrElse(idx) { "" }.trim()
        }
        val issue = col("issue")
        val matchNo = col("match_no").toIntOrNull()
            ?: throw IllegalArgumentException("CSV第${sourceRowIndex}行match_no无效")
        val home = col("home_team")
        val away = col("away_team")
        val kickoff = col("kickoff_at")
        val captured = col("captured_at")
        val ph = col("p_home").toDoubleOrNull()
            ?: throw IllegalArgumentException("CSV第${sourceRowIndex}行p_home无效")
        val pd = col("p_draw").toDoubleOrNull()
            ?: throw IllegalArgumentException("CSV第${sourceRowIndex}行p_draw无效")
        val pa = col("p_away").toDoubleOrNull()
            ?: throw IllegalArgumentException("CSV第${sourceRowIndex}行p_away无效")

        require(issue.isNotBlank()) { "CSV第${sourceRowIndex}行issue为空" }
        require(matchNo in 1..14) { "CSV第${sourceRowIndex}行match_no必须是1..14" }
        require(home.isNotBlank() && away.isNotBlank()) { "CSV第${sourceRowIndex}行主/客队不能为空" }
        require(kickoff.isNotBlank() && captured.isNotBlank()) {
            "CSV第${sourceRowIndex}行必须提供kickoff_at和captured_at"
        }

        val league = col("league").ifBlank { null }
        val mHome = col("market_home").toDoubleOrNull()
        val mDraw = col("market_draw").toDoubleOrNull()
        val mAway = col("market_away").toDoubleOrNull()
        val sha256 = col("sha256").ifBlank { null }
        val actual = col("actual").ifBlank { null }

        return ImportedForecastRow(
            sourceRowIndex = sourceRowIndex, issue = issue, matchNo = matchNo,
            league = league, homeTeam = home, awayTeam = away,
            kickoffAt = kickoff, capturedAt = captured,
            pHome = ph, pDraw = pd, pAway = pa,
            marketHome = mHome, marketDraw = mDraw, marketAway = mAway,
            expectedSHA256 = sha256, actual = actual
        )
    }

    // ==================== JSON ====================

    /**
     * Lightweight JSON parser sufficient for our known schema. No external
     * dependency added — Android-side we don't want to force a library, and
     * unit tests need this to run on the JVM.
     *
     * Expected shape:
     *   {
     *     "metadata": {
     *       "source_name": "...",
     *       "source_url": "...",
     *       "freeze_at": "2026-10-09T23:55:00Z",
     *       "issue": "2026123",
     *       "sha256": "..."   // optional, computed from rows
     *     },
     *     "rows": [
     *       { "match_no": 1, "home_team": "...", ... },
     *       ...
     *     ]
     *   }
     */
    fun importJson(
        rawText: String,
        sourceNameOverride: String? = null,
        sourceUrlOverride: String? = null
    ): ImportBatchResult {
        val json = JsonMini.parse(rawText)
        require(json is JsonMini.Object) { "JSON根节点必须是对象" }
        val meta = json["metadata"] as? JsonMini.Object ?: error("缺少metadata节点")
        val rowsNode = json["rows"] as? JsonMini.Array ?: error("缺少rows数组")

        val sourceName = sourceNameOverride
            ?: meta.str("source_name") ?: error("metadata缺少source_name")
        val sourceUrl = sourceUrlOverride
            ?: meta.str("source_url") ?: error("metadata缺少source_url")
        val metaIssue = meta.str("issue")   // optional per-row override; metadata default

        val rawRows = rowsNode.items.mapIndexed { idx, node ->
            val obj = node as? JsonMini.Object
                ?: throw IllegalArgumentException("rows[$idx]必须是对象")
            parseJsonRow(obj, idx + 1, metaIssue)
        }
        return finalise(rawRows, sourceName, sourceUrl, rawText.toByteArray(Charsets.UTF_8))
    }

    private fun parseJsonRow(node: JsonMini.Object, sourceRowIndex: Int, defaultIssue: String? = null): ImportedForecastRow {
        fun str(key: String, required: Boolean = true): String? =
            node.str(key) ?: if (required) null else null.also { if (required) error("rows[$sourceRowIndex]缺少$key") }

        val issue = node.str("issue") ?: defaultIssue
            ?: error("rows[$sourceRowIndex]缺少issue（需在metadata或row中提供）")
        val matchNo = node.int("match_no") ?: error("rows[$sourceRowIndex]缺少match_no")
        val home = str("home_team") ?: error("rows[$sourceRowIndex]缺少home_team")
        val away = str("away_team") ?: error("rows[$sourceRowIndex]缺少away_team")
        val kickoff = str("kickoff_at") ?: error("rows[$sourceRowIndex]缺少kickoff_at")
        val captured = str("captured_at") ?: error("rows[$sourceRowIndex]缺少captured_at")
        val ph = node.double("p_home") ?: error("rows[$sourceRowIndex]缺少p_home")
        val pd = node.double("p_draw") ?: error("rows[$sourceRowIndex]缺少p_draw")
        val pa = node.double("p_away") ?: error("rows[$sourceRowIndex]缺少p_away")

        require(matchNo in 1..14) { "rows[$sourceRowIndex].match_no必须为1..14" }

        return ImportedForecastRow(
            sourceRowIndex = sourceRowIndex, issue = issue, matchNo = matchNo,
            league = node.str("league"), homeTeam = home, awayTeam = away,
            kickoffAt = kickoff, capturedAt = captured,
            pHome = ph, pDraw = pd, pAway = pa,
            marketHome = node.double("market_home"),
            marketDraw = node.double("market_draw"),
            marketAway = node.double("market_away"),
            expectedSHA256 = node.str("sha256"),
            actual = node.str("actual")
        )
    }

    // ==================== shared finalisation ====================

    private fun finalise(
        rawRows: List<ImportedForecastRow>,
        sourceName: String,
        sourceUrl: String,
        fileBytes: ByteArray
    ): ImportBatchResult {
        require(rawRows.isNotEmpty()) { "未提供任何数据行" }
        val issues = rawRows.map { it.issue }.toSet()
        require(issues.size == 1) { "一次导入只能包含一个体彩期号，实际包含：${issues.joinToString(",")}" }
        val issue = issues.single()

        val sorted = rawRows.sortedBy { it.matchNo }
        require(sorted.map { it.matchNo } == (1..14).toList()) {
            "每期必须完整包含1至14场，实际场次号：${sorted.map { it.matchNo }}"
        }

        val capturedInstant = sorted.map { Instant.parse(it.capturedAt) }.min()
            ?: error("无法从数据行得到冻结时间")
        val freezeAt = capturedInstant.toString()

        val fileSha256 = Hashing.sha256Hex(fileBytes)

        val results = sorted.map { row ->
            val recomputed = Hashing.forecastRowHash(
                issue = row.issue, matchNo = row.matchNo,
                home = row.homeTeam, away = row.awayTeam,
                kickoffUtc = row.kickoffAt, capturedUtc = row.capturedAt,
                pH = row.pHome, pD = row.pDraw, pA = row.pAway
            )
            val audit = DataAuditor.auditRow(
                kickoffUtc = row.kickoffAt,
                capturedUtc = row.capturedAt,
                probabilities = Triple(row.pHome, row.pDraw, row.pAway),
                checksum = row.expectedSHA256,
                recomputedChecksum = if (row.expectedSHA256 != null) recomputed else null,
                actual = row.actual
            )
            ImportRowResult(row, audit)
        }

        // Compute full-issue snapshot hash (14 rows) for the persisted version.
        val kickoffMap = sorted.associate { it.matchNo to it.kickoffAt }
        val probMap = sorted.associate { it.matchNo to Triple(it.pHome, it.pDraw, it.pAway) }
        val versionSha256 = Hashing.predictionSnapshotHash(issue, kickoffMap, freezeAt, probMap)

        val batchGrade = results.maxOf { it.audit.grade }  // worst grade in the batch
        val okForBacktest = results.all { it.audit.okForBacktest }
        val rowsRejected = results.count { it.audit.findings.any { f -> f.severity == AuditFinding.Severity.HARD_REJECT } }

        val findingsJson = buildString {
            append('[')
            results.forEachIndexed { idx, r ->
                if (idx > 0) append(',')
                r.audit.findings.forEachIndexed { j, f ->
                    if (j > 0 || idx > 0) append(',')
                    append("""{"row":${r.row.sourceRowIndex},"match_no":${r.row.matchNo},"severity":"${f.severity.name}","code":"${f.code}","message":"${escape(f.message)}"}""")
                }
            }
            append(']')
        }

        return ImportBatchResult(
            issue = issue, sourceName = sourceName, sourceUrl = sourceUrl,
            freezeAt = freezeAt, sha256 = fileSha256, versionSha256 = versionSha256,
            grade = batchGrade,
            findingsJson = findingsJson,
            rows = results, rowsImported = results.size - rowsRejected,
            rowsRejected = rowsRejected, okForBacktest = okForBacktest
        )
    }

    private fun escape(s: String): String = s
        .replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\n", "\\n").replace("\r", "\\r")

    /**
     * If the batch is good enough, build a persisted [PredictionVersion] plus
     * its 14 rows and a mapping row. Caller decides whether to actually save.
     */
    fun buildPredictionVersion(batch: ImportBatchResult): Pair<PredictionVersion, List<PredictionVersionRow>> {
        val versionId = "v${System.currentTimeMillis()}"
        val auditJson = buildString {
            append("""{"issue":"${batch.issue}","source":"${escape(batch.sourceName)}","source_url":"${escape(batch.sourceUrl)}","freeze_at":"${batch.freezeAt}","batch_grade":"${batch.grade.name}","rows":""")
            append(batch.findingsJson)
            append('}')
        }
        val version = PredictionVersion(
            versionId = versionId, issue = batch.issue,
            modelName = null, sourceName = batch.sourceName, sourceUrl = batch.sourceUrl,
            capturedAt = batch.freezeAt, sha256 = batch.versionSha256,
            grade = batch.grade, auditJson = auditJson,
            createdAt = System.currentTimeMillis().toString()
        )
        val rows = batch.rows.map { r ->
            PredictionVersionRow(
                versionId = versionId, issue = r.row.issue,
                matchNo = r.row.matchNo, league = r.row.league,
                homeTeam = r.row.homeTeam, awayTeam = r.row.awayTeam,
                kickoffAt = r.row.kickoffAt,
                pH = r.row.pHome, pD = r.row.pDraw, pA = r.row.pAway,
                marketHome = r.row.marketHome, marketDraw = r.row.marketDraw, marketAway = r.row.marketAway
            )
        }
        return version to rows
    }
}

// ======================================================================
// Minimal JSON parser. Internal to this file — do not expose.
// Supports objects, arrays, strings (with escapes), numbers, booleans, null.
// ======================================================================
private sealed class JsonMini {
    data class Object(val map: Map<String, JsonMini>) : JsonMini() {
        operator fun get(key: String): JsonMini? = map[key]
        fun str(key: String): String? = (map[key] as? Str)?.value
        fun int(key: String): Int? = (map[key] as? Num)?.value?.let { v ->
            if (v.isFinite()) v.toInt() else null
        }
        fun double(key: String): Double? = (map[key] as? Num)?.value
    }
    data class Array(val items: List<JsonMini>) : JsonMini()
    data class Str(val value: String) : JsonMini()
    data class Num(val value: Double) : JsonMini()
    data class Bool(val value: Boolean) : JsonMini()
    object Null : JsonMini()

    companion object {
        fun parse(text: String): JsonMini {
            val p = Parser(text)
            p.skipWs()
            val v = p.read()
            p.skipWs()
            require(p.eof()) { "JSON末尾多余字符：位置${p.pos}" }
            return v
        }
    }

    private class Parser(private val src: String) {
        var pos = 0
        fun eof() = pos >= src.length
        fun peek() = src[pos]
        fun skipWs() {
            while (!eof() && src[pos] in " \t\r\n") pos++
        }
        fun read(): JsonMini {
            skipWs()
            require(!eof()) { "意外的JSON结束" }
            return when (peek()) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> Str(readString())
                't', 'f' -> readBool()
                'n' -> readNull()
                else -> readNumber()
            }
        }
        private fun readObject(): JsonMini {
            pos++ // consume '{'
            val map = mutableMapOf<String, JsonMini>()
            skipWs()
            if (peek() == '}') { pos++; return Object(map) }
            while (true) {
                skipWs()
                val key = readString()
                skipWs(); require(peek() == ':') { "缺少冒号" }; pos++
                skipWs()
                val value = read()
                map[key] = value
                skipWs()
                when {
                    peek() == ',' -> { pos++ }
                    peek() == '}' -> { pos++; break }
                    else -> error("对象语法错误，位置$pos")
                }
            }
            return Object(map)
        }
        private fun readArray(): JsonMini {
            pos++ // consume '['
            val items = mutableListOf<JsonMini>()
            skipWs()
            if (peek() == ']') { pos++; return Array(items) }
            while (true) {
                skipWs()
                items += read()
                skipWs()
                when {
                    peek() == ',' -> { pos++ }
                    peek() == ']' -> { pos++; break }
                    else -> error("数组语法错误，位置$pos")
                }
            }
            return Array(items)
        }
        private fun readString(): String {
            require(peek() == '"') { "字符串必须以\"开头" }
            pos++
            val sb = StringBuilder()
            while (!eof()) {
                val ch = src[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        require(!eof()) { "转义序列不完整" }
                        sb.append(when (val e = src[pos++]) {
                            '"' -> '"'
                            '\\' -> '\\'
                            '/' -> '/'
                            'n' -> '\n'
                            't' -> '\t'
                            'r' -> '\r'
                            'b' -> '\b'
                            'f' -> '\u000C'
                            'u' -> {
                                val hex = src.substring(pos, pos + 4)
                                pos += 4
                                hex.toInt(16).toChar()
                            }
                            else -> e
                        })
                    }
                    else -> sb.append(ch)
                }
            }
            error("未闭合的字符串")
        }
        private fun readNumber(): JsonMini {
            val start = pos
            if (peek() == '-') pos++
            while (!eof() && src[pos] in "0123456789.eE+-") pos++
            val text = src.substring(start, pos)
            val d = text.toDoubleOrNull() ?: error("无法解析数字$text")
            return Num(d)
        }
        private fun readBool(): JsonMini {
            return when {
                src.startsWith("true", pos) -> { pos += 4; Bool(true) }
                src.startsWith("false", pos) -> { pos += 5; Bool(false) }
                else -> error("非法布尔值，位置$pos")
            }
        }
        private fun readNull(): JsonMini {
            require(src.startsWith("null", pos)) { "非法null，位置$pos" }
            pos += 4
            return Null
        }
    }
}
