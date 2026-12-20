package com.openai.sfc14

/**
 * Portable JSON backup of the prediction history that must never be lost:
 * complete historical rounds plus every model's raw forecast rows.
 *
 * Format:
 * `{"magic":"SFC14_BACKUP","schema":1,"sha256":"...","bundle":{...}}`
 * where `sha256` is the SHA-256 of MiniJson.stringify(bundle). A restore
 * refuses to proceed when the checksum or schema does not match.
 */
data class BackupBundle(
    val schemaVersion: Int,
    val appVersion: String,
    val exportedAtUtc: String,
    val rounds: List<HistoricalRound>,
    val forecastsByModel: Map<String, List<HistoricalForecast>>
) {
    val forecastCount: Int get() = forecastsByModel.values.sumOf { it.size }
}

data class BackupResult(
    val ok: Boolean,
    val bundle: BackupBundle?,
    val sha256: String?,
    val error: String?
)

object DataBackup {

    const val MAGIC = "SFC14_BACKUP"
    const val SCHEMA_VERSION = 1

    fun bundle(
        appVersion: String,
        exportedAtUtc: String,
        rounds: List<HistoricalRound>,
        forecastsByModel: Map<String, List<HistoricalForecast>>
    ): BackupBundle {
        require(appVersion.isNotBlank()) { "备份缺少应用版本" }
        require(exportedAtUtc.endsWith("Z") && runCatching { java.time.Instant.parse(exportedAtUtc) }.isSuccess) {
            "备份导出时间必须是UTC"
        }
        return BackupBundle(SCHEMA_VERSION, appVersion, exportedAtUtc, rounds, forecastsByModel)
    }

    fun encode(bundle: BackupBundle): String {
        val body = bodyJson(bundle)
        val sha = Hashing.sha256Hex(MiniJson.stringify(body))
        return MiniJson.stringify(
            MiniJson.obj(
                "magic" to MiniJson.str(MAGIC),
                "schema" to MiniJson.num(bundle.schemaVersion),
                "sha256" to MiniJson.str(sha),
                "bundle" to body
            )
        )
    }

    fun decode(text: String): BackupResult {
        return try {
            val root = MiniJson.parse(text).asObject()
                ?: return BackupResult(false, null, null, "备份根节点必须是对象")
            val magic = root.stringOrNull("magic")
            if (magic != MAGIC) {
                return BackupResult(false, null, null, "不是SFC14备份文件（magic=$magic）")
            }
            val schema = root.intOrNull("schema")
            if (schema != SCHEMA_VERSION) {
                return BackupResult(false, null, null, "不支持的备份版本：$schema（当前支持$SCHEMA_VERSION）")
            }
            val reportedSha = root.stringOrNull("sha256")?.trim().orEmpty()
            val bundleNode = root["bundle"]
                ?: return BackupResult(false, null, null, "备份缺少bundle")
            val computedSha = Hashing.sha256Hex(MiniJson.stringify(bundleNode))
            if (!computedSha.equals(reportedSha, ignoreCase = true)) {
                return BackupResult(
                    false, null, computedSha,
                    "备份校验失败：SHA-256不匹配（文件${reportedSha.take(12)}…，计算${computedSha.take(12)}…）"
                )
            }
            val bundle = parseBundle(bundleNode.asObject()
                ?: return BackupResult(false, null, computedSha, "bundle必须是对象"))
            BackupResult(true, bundle, computedSha, null)
        } catch (e: Exception) {
            BackupResult(false, null, null, "备份解析失败：${e.message}")
        }
    }

    fun summary(bundle: BackupBundle): String = buildString {
        appendLine("备份版本：${bundle.schemaVersion}  应用版本：${bundle.appVersion}")
        appendLine("导出时间：${bundle.exportedAtUtc}")
        appendLine("历史期次：${bundle.rounds.size}期")
        appendLine("模型快照：${bundle.forecastsByModel.size}个模型 / ${bundle.forecastCount}条")
        if (bundle.rounds.isNotEmpty()) {
            appendLine("期号：${bundle.rounds.joinToString("、") { it.issue }}")
        }
    }

    private fun bodyJson(bundle: BackupBundle): JsonValue.Obj = MiniJson.obj(
        "schema_version" to MiniJson.num(bundle.schemaVersion),
        "app_version" to MiniJson.str(bundle.appVersion),
        "exported_at" to MiniJson.str(bundle.exportedAtUtc),
        "rounds" to MiniJson.arr(bundle.rounds.map { roundJson(it) }),
        "forecasts" to JsonValue.Obj(
            bundle.forecastsByModel.entries.associate { (model, rows) ->
                model to MiniJson.arr(rows.map { forecastJson(it) })
            }
        )
    )

    private fun roundJson(round: HistoricalRound): JsonValue.Obj = MiniJson.obj(
        "issue" to MiniJson.str(round.issue),
        "freeze_utc" to MiniJson.str(round.freezeUtc),
        "grade" to MiniJson.str(round.grade.name),
        "matches" to MiniJson.arr(round.matches.map { m ->
            MiniJson.obj(
                "match_no" to MiniJson.num(m.matchNo),
                "league" to MiniJson.str(m.league),
                "home_team" to MiniJson.str(m.homeTeam),
                "away_team" to MiniJson.str(m.awayTeam),
                "kickoff_utc" to MiniJson.str(m.kickoffUtc),
                "actual" to MiniJson.str(m.actual),
                "home_goals" to MiniJson.nullable(m.homeGoals?.let { MiniJson.num(it) }),
                "away_goals" to MiniJson.nullable(m.awayGoals?.let { MiniJson.num(it) }),
                "market_home" to MiniJson.nullable(m.marketHome?.let { MiniJson.num(it) }),
                "market_draw" to MiniJson.nullable(m.marketDraw?.let { MiniJson.num(it) }),
                "market_away" to MiniJson.nullable(m.marketAway?.let { MiniJson.num(it) })
            )
        })
    )

    private fun forecastJson(f: HistoricalForecast): JsonValue.Obj = MiniJson.obj(
        "issue" to MiniJson.str(f.issue),
        "match_no" to MiniJson.num(f.matchNo),
        "kickoff_at" to MiniJson.str(f.kickoffAt),
        "captured_at" to MiniJson.str(f.capturedAt),
        "p_home" to MiniJson.num(f.pHome),
        "p_draw" to MiniJson.num(f.pDraw),
        "p_away" to MiniJson.num(f.pAway),
        "actual" to MiniJson.str(f.actual),
        "actual_status" to MiniJson.str(f.actualStatus)
    )

    private fun parseBundle(o: Map<String, JsonValue>): BackupBundle {
        val version = o.intOrNull("schema_version")
            ?: throw IllegalArgumentException("bundle缺少schema_version")
        require(version == SCHEMA_VERSION) { "bundle版本不支持：$version" }
        val appVersion = o.stringOrNull("app_version")?.trim().orEmpty()
        require(appVersion.isNotBlank()) { "bundle缺少app_version" }
        val exportedAt = o.stringOrNull("exported_at")?.trim().orEmpty()
        require(exportedAt.isNotBlank()) { "bundle缺少exported_at" }
        val rounds = (o["rounds"].asArray() ?: emptyList()).map { parseRound(it) }
        val forecastsNode = o["forecasts"].asObject() ?: emptyMap()
        val forecasts = forecastsNode.entries.associate { (model, node) ->
            model to (node.asArray() ?: emptyList()).map { parseForecast(it) }
        }
        return BackupBundle(version, appVersion, exportedAt, rounds, forecasts)
    }

    private fun parseRound(node: JsonValue): HistoricalRound {
        val o = node.asObject() ?: throw IllegalArgumentException("历史期次必须是对象")
        val issue = o.stringOrNull("issue")?.trim().orEmpty()
        require(issue.isNotBlank()) { "历史期次缺少期号" }
        val freeze = o.stringOrNull("freeze_utc")?.trim().orEmpty()
        require(freeze.isNotBlank()) { "历史期次缺少freeze_utc" }
        val grade = runCatching { TrustGrade.valueOf(o.stringOrNull("grade").orEmpty()) }.getOrElse {
            throw IllegalArgumentException("历史期次${issue}可信等级无效")
        }
        val matches = (o["matches"].asArray() ?: emptyList()).map { m ->
            val mo = m.asObject() ?: throw IllegalArgumentException("场次必须是对象")
            val matchNo = mo.intOrNull("match_no") ?: throw IllegalArgumentException("场次缺少match_no")
            require(matchNo in 1..14) { "场次编号必须为1至14：$matchNo" }
            RoundMatch(
                matchNo = matchNo,
                league = mo.stringOrNull("league").orEmpty(),
                homeTeam = mo.stringOrNull("home_team").orEmpty(),
                awayTeam = mo.stringOrNull("away_team").orEmpty(),
                kickoffUtc = mo.stringOrNull("kickoff_utc").orEmpty(),
                actual = mo.stringOrNull("actual").orEmpty(),
                homeGoals = mo.intOrNull("home_goals"),
                awayGoals = mo.intOrNull("away_goals"),
                marketHome = mo.doubleOrNull("market_home"),
                marketDraw = mo.doubleOrNull("market_draw"),
                marketAway = mo.doubleOrNull("market_away")
            )
        }
        return HistoricalRound(issue, freeze, matches, grade)
    }

    private fun parseForecast(node: JsonValue): HistoricalForecast {
        val o = node.asObject() ?: throw IllegalArgumentException("预测快照必须是对象")
        return HistoricalForecast(
            issue = o.stringOrNull("issue").orEmpty(),
            matchNo = o.intOrNull("match_no") ?: throw IllegalArgumentException("预测快照缺少match_no"),
            kickoffAt = o.stringOrNull("kickoff_at").orEmpty(),
            capturedAt = o.stringOrNull("captured_at").orEmpty(),
            pHome = o.doubleOrNull("p_home") ?: throw IllegalArgumentException("预测快照缺少p_home"),
            pDraw = o.doubleOrNull("p_draw") ?: throw IllegalArgumentException("预测快照缺少p_draw"),
            pAway = o.doubleOrNull("p_away") ?: throw IllegalArgumentException("预测快照缺少p_away"),
            actual = o.stringOrNull("actual").orEmpty(),
            actualStatus = o.stringOrNull("actual_status") ?: "NORMAL"
        )
    }
}
