package com.openai.sfc14

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Locale

data class ReviewLine(
    val schemeTitle: String,
    val cost: Int,
    val combinations: Int,
    val singleHits: Int,
    val fullyCovered: Boolean
)

data class OddsHistoryReport(
    val issue: String,
    val movements: List<OddsMovement>,
    val missingKickoffMatches: List<Int>,
    val snapshotCount: Int
)

data class OfflineCacheSummary(
    val issue: String,
    val savedAt: String,
    val sourceName: String,
    val grade: TrustGrade
)

class DbHelper(context: Context) : SQLiteOpenHelper(context, "sfc14_local.db", null, 6) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE issues(
                issue TEXT PRIMARY KEY,
                updated_at TEXT NOT NULL
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE matches(
                issue TEXT NOT NULL,
                match_no INTEGER NOT NULL,
                home_team TEXT,
                away_team TEXT,
                league TEXT,
                kickoff_at TEXT,
                p_home REAL NOT NULL,
                p_draw REAL NOT NULL,
                p_away REAL NOT NULL,
                actual TEXT,
                actual_status TEXT NOT NULL DEFAULT 'NORMAL',
                PRIMARY KEY(issue, match_no)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE predictions(
                issue TEXT NOT NULL,
                scheme_id TEXT NOT NULL,
                scheme_title TEXT NOT NULL,
                double_matches TEXT NOT NULL,
                combinations INTEGER NOT NULL,
                cost_yuan INTEGER NOT NULL,
                base_picks TEXT NOT NULL,
                selected_picks TEXT NOT NULL,
                created_at TEXT NOT NULL,
                PRIMARY KEY(issue, scheme_id)
            )
        """.trimIndent())
        createV2Tables(db)
        createV3Tables(db)
        createV4Tables(db)
        createV5Tables(db)
        createV6Tables(db)
    }

    // ---------- v2 tables ----------
    private fun createV2Tables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS data_sources(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                source_name TEXT NOT NULL,
                source_url TEXT NOT NULL,
                record_type TEXT NOT NULL,
                fetched_at TEXT NOT NULL,
                checksum TEXT,
                verification_status TEXT NOT NULL DEFAULT 'UNVERIFIED'
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS odds_snapshots(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                issue TEXT NOT NULL,
                match_no INTEGER NOT NULL,
                source_name TEXT NOT NULL,
                source_url TEXT NOT NULL,
                captured_at TEXT NOT NULL,
                odds_home REAL NOT NULL,
                odds_draw REAL NOT NULL,
                odds_away REAL NOT NULL,
                FOREIGN KEY(issue, match_no) REFERENCES matches(issue, match_no)
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_odds_issue_match_time ON odds_snapshots(issue, match_no, captured_at)")
    }

    // ---------- v3 tables (v0.5) ----------
    private fun createV3Tables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS external_predictions(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                source_name TEXT NOT NULL,
                source_url TEXT NOT NULL,
                format TEXT NOT NULL,       -- 'CSV' or 'JSON'
                freeze_at TEXT NOT NULL,    -- when the external dataset was frozen (UTC)
                issue TEXT,
                sha256 TEXT NOT NULL,
                grade TEXT NOT NULL,        -- A/B/C/D
                findings_json TEXT,
                rows_imported INTEGER NOT NULL,
                rows_rejected INTEGER NOT NULL,
                created_at TEXT NOT NULL
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS prediction_versions(
                version_id TEXT PRIMARY KEY,
                issue TEXT NOT NULL,
                model_name TEXT,
                source_name TEXT,
                source_url TEXT,
                captured_at TEXT NOT NULL,   -- freeze time
                sha256 TEXT NOT NULL,
                grade TEXT NOT NULL,
                audit_json TEXT,
                created_at TEXT NOT NULL
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_pv_issue ON prediction_versions(issue)")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS prediction_version_rows(
                version_id TEXT NOT NULL,
                issue TEXT NOT NULL,
                match_no INTEGER NOT NULL,
                league TEXT,
                home_team TEXT NOT NULL,
                away_team TEXT NOT NULL,
                kickoff_at TEXT NOT NULL,
                p_home REAL NOT NULL,
                p_draw REAL NOT NULL,
                p_away REAL NOT NULL,
                market_home REAL,
                market_draw REAL,
                market_away REAL,
                PRIMARY KEY(version_id, match_no)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS odds_history(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                issue TEXT NOT NULL,
                match_no INTEGER NOT NULL,
                source_name TEXT NOT NULL,
                captured_at TEXT NOT NULL,
                odds_home REAL NOT NULL,
                odds_draw REAL NOT NULL,
                odds_away REAL NOT NULL,
                implied_home REAL,
                implied_draw REAL,
                implied_away REAL,
                shin_home REAL,
                shin_draw REAL,
                shin_away REAL
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_oh_issue_match_time ON odds_history(issue, match_no, captured_at)")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS data_audit(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                kind TEXT NOT NULL,          -- 'MATCH_ROW', 'PREDICTION', 'ODDS_SNAPSHOT', 'EXTERNAL_IMPORT'
                target_id TEXT NOT NULL,
                grade TEXT NOT NULL,
                code TEXT NOT NULL,
                message TEXT,
                created_at TEXT NOT NULL
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_da_target ON data_audit(kind, target_id)")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS match_mapping(
                external_id TEXT PRIMARY KEY,
                external_league TEXT,
                external_home TEXT,
                external_away TEXT,
                external_kickoff TEXT,
                sfc14_issue TEXT,
                sfc14_match_no INTEGER,
                matched_at TEXT,
                confidence INTEGER NOT NULL DEFAULT 0 -- 0-100
            )
        """.trimIndent())
    }

    // ---------- v4 tables (v0.6 historical data & model comparison) ----------
    private fun createV4Tables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS rounds(
                issue TEXT PRIMARY KEY,
                freeze_at TEXT NOT NULL,
                grade TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS round_matches(
                issue TEXT NOT NULL,
                match_no INTEGER NOT NULL,
                league TEXT,
                home_team TEXT NOT NULL,
                away_team TEXT NOT NULL,
                kickoff_at TEXT NOT NULL,
                actual TEXT NOT NULL,
                home_goals INTEGER,
                away_goals INTEGER,
                market_home REAL,
                market_draw REAL,
                market_away REAL,
                PRIMARY KEY(issue, match_no)
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_round_matches_issue ON round_matches(issue)")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS model_registry(
                model_name TEXT PRIMARY KEY,
                version TEXT NOT NULL,
                kind TEXT NOT NULL,
                params_json TEXT,
                created_at TEXT NOT NULL
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS model_comparison(
                issue TEXT NOT NULL,
                model_name TEXT NOT NULL,
                p_home REAL NOT NULL,
                p_draw REAL NOT NULL,
                p_away REAL NOT NULL,
                brier REAL NOT NULL,
                log_loss REAL NOT NULL,
                created_at TEXT NOT NULL,
                PRIMARY KEY(issue, model_name)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS round_backtest(
                issue TEXT NOT NULL,
                model_name TEXT NOT NULL,
                single_hits INTEGER NOT NULL,
                double_one_covered INTEGER NOT NULL,
                double_two_covered INTEGER NOT NULL,
                expected_single_hits REAL NOT NULL,
                created_at TEXT NOT NULL,
                PRIMARY KEY(issue, model_name)
            )
        """.trimIndent())
    }

    // ---------- v5 tables (v0.8 double selection & strategy benchmark) ----------
    private fun createV5Tables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS model_forecasts(
                issue TEXT NOT NULL,
                model_name TEXT NOT NULL,
                match_no INTEGER NOT NULL,
                kickoff_at TEXT NOT NULL,
                captured_at TEXT NOT NULL,
                p_home REAL NOT NULL,
                p_draw REAL NOT NULL,
                p_away REAL NOT NULL,
                actual TEXT NOT NULL,
                actual_status TEXT NOT NULL DEFAULT 'NORMAL',
                created_at TEXT NOT NULL,
                PRIMARY KEY(issue, model_name, match_no)
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_model_forecasts_lookup ON model_forecasts(model_name, issue)")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS selection_plans(
                issue TEXT NOT NULL,
                tier TEXT NOT NULL,
                strategy TEXT NOT NULL,
                double_matches TEXT NOT NULL,
                combinations INTEGER NOT NULL,
                cost_yuan INTEGER NOT NULL,
                baseline_coverage REAL NOT NULL,
                full_coverage REAL NOT NULL,
                coverage_lift REAL NOT NULL,
                expected_hits REAL NOT NULL,
                created_at TEXT NOT NULL,
                PRIMARY KEY(issue, tier, strategy)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS selection_plan_rows(
                issue TEXT NOT NULL,
                tier TEXT NOT NULL,
                strategy TEXT NOT NULL,
                match_no INTEGER NOT NULL,
                single_prob REAL NOT NULL,
                double_prob REAL NOT NULL,
                ratio REAL NOT NULL,
                is_double INTEGER NOT NULL,
                selected TEXT NOT NULL,
                PRIMARY KEY(issue, tier, strategy, match_no)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS strategy_benchmark(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                test_issue_count INTEGER NOT NULL,
                strategy TEXT NOT NULL,
                one_cover_count INTEGER NOT NULL,
                two_cover_count INTEGER NOT NULL,
                mean_single_hits REAL NOT NULL,
                mean_one_coverage REAL NOT NULL,
                mean_two_coverage REAL NOT NULL,
                mean_baseline_coverage REAL NOT NULL,
                created_at TEXT NOT NULL
            )
        """.trimIndent())
    }

    // ---------- v6 tables (v0.9 offline cache & backup audit) ----------
    private fun createV6Tables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS offline_cache(
                issue TEXT PRIMARY KEY,
                saved_at TEXT NOT NULL,
                source_name TEXT NOT NULL,
                source_url TEXT NOT NULL,
                grade TEXT NOT NULL,
                sha256 TEXT NOT NULL,
                payload_json TEXT NOT NULL
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_offline_cache_time ON offline_cache(saved_at)")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS odds_match_meta(
                issue TEXT NOT NULL,
                match_no INTEGER NOT NULL,
                league TEXT,
                home_team TEXT NOT NULL,
                away_team TEXT NOT NULL,
                kickoff_at TEXT NOT NULL,
                source_name TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                PRIMARY KEY(issue, match_no)
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS backup_log(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                kind TEXT NOT NULL,          -- EXPORT / IMPORT
                file_name TEXT NOT NULL,
                sha256 TEXT NOT NULL,
                round_count INTEGER NOT NULL,
                forecast_count INTEGER NOT NULL,
                created_at TEXT NOT NULL
            )
        """.trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE matches ADD COLUMN actual_status TEXT NOT NULL DEFAULT 'NORMAL'")
            createV2Tables(db)
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE matches ADD COLUMN league TEXT")
            db.execSQL("ALTER TABLE matches ADD COLUMN kickoff_at TEXT")
            createV3Tables(db)
        }
        if (oldVersion < 4) {
            createV4Tables(db)
        }
        if (oldVersion < 5) {
            createV5Tables(db)
        }
        if (oldVersion < 6) {
            createV6Tables(db)
        }
    }

    // ==================== Issue / Match helpers ====================

    fun savePrediction(issue: String, matches: List<MatchInput>, schemes: List<Scheme>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val issueValues = ContentValues().apply {
                put("issue", issue)
                put("updated_at", System.currentTimeMillis().toString())
            }
            db.insertWithOnConflict("issues", null, issueValues, SQLiteDatabase.CONFLICT_REPLACE)

            matches.forEach { m ->
                val values = ContentValues().apply {
                    put("issue", issue)
                    put("match_no", m.matchNo)
                    put("home_team", m.home)
                    put("away_team", m.away)
                    put("p_home", m.pHome)
                    put("p_draw", m.pDraw)
                    put("p_away", m.pAway)
                    put("actual", m.actual)
                }
                db.insertWithOnConflict("matches", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }

            schemes.forEach { s ->
                val values = ContentValues().apply {
                    put("issue", issue)
                    put("scheme_id", s.id)
                    put("scheme_title", s.title)
                    put("double_matches", s.doubleMatches.joinToString(","))
                    put("combinations", s.combinations)
                    put("cost_yuan", s.costYuan)
                    put("base_picks", s.picks.joinToString(";") { it.basePick })
                    put("selected_picks", s.picks.joinToString(";") { it.selected.joinToString("+") })
                    put("created_at", System.currentTimeMillis().toString())
                }
                db.insertWithOnConflict("predictions", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun saveActualResults(issue: String, actuals: List<String?>) {
        val db = writableDatabase
        val now = System.currentTimeMillis().toString()
        db.beginTransaction()
        try {
            actuals.forEachIndexed { index, code ->
                val values = ContentValues().apply { put("actual", code) }
                db.update("matches", values, "issue=? AND match_no=?", arrayOf(issue, (index + 1).toString()))
            }
            val issueV = ContentValues().apply { put("updated_at", now) }
            db.update("issues", issueV, "issue=?", arrayOf(issue))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun review(issue: String): List<ReviewLine> {
        val actuals = mutableListOf<String?>()
        readableDatabase.rawQuery(
            "SELECT actual FROM matches WHERE issue=? ORDER BY match_no",
            arrayOf(issue)
        ).use { c -> while (c.moveToNext()) actuals.add(c.getString(0)) }

        if (actuals.size != 14 || actuals.any { it.isNullOrBlank() }) return emptyList()

        val lines = mutableListOf<ReviewLine>()
        readableDatabase.rawQuery(
            "SELECT scheme_title, combinations, cost_yuan, base_picks, selected_picks FROM predictions WHERE issue=? ORDER BY cost_yuan",
            arrayOf(issue)
        ).use { c ->
            while (c.moveToNext()) {
                val title = c.getString(0)
                val combinations = c.getInt(1)
                val cost = c.getInt(2)
                val base = c.getString(3).split(";")
                val selected = c.getString(4).split(";").map { it.split("+").toSet() }
                val hits = base.zip(actuals).count { (b, a) -> b == a }
                val covered = selected.size == 14 && selected.zip(actuals).all { (choices, actual) -> actual != null && actual in choices }
                lines.add(ReviewLine(title, cost, combinations, hits, covered))
            }
        }
        return lines
    }

    // ==================== Odds snapshot ====================

    fun saveOddsSnapshot(snapshot: OddsSnapshot) {
        snapshot.validate()
        val values = ContentValues().apply {
            put("issue", snapshot.issue)
            put("match_no", snapshot.matchNo)
            put("source_name", snapshot.sourceName)
            put("source_url", snapshot.sourceUrl)
            put("captured_at", snapshot.capturedAt)
            put("odds_home", snapshot.homeOdds)
            put("odds_draw", snapshot.drawOdds)
            put("odds_away", snapshot.awayOdds)
        }
        writableDatabase.insertOrThrow("odds_snapshots", null, values)
    }

    fun recordDataSource(
        sourceName: String,
        sourceUrl: String,
        recordType: String,
        fetchedAt: String,
        checksum: String? = null,
        verificationStatus: String = "UNVERIFIED"
    ) {
        require(sourceName.isNotBlank() && sourceUrl.startsWith("https://"))
        require(recordType.isNotBlank() && fetchedAt.isNotBlank())
        val values = ContentValues().apply {
            put("source_name", sourceName)
            put("source_url", sourceUrl)
            put("record_type", recordType)
            put("fetched_at", fetchedAt)
            put("checksum", checksum)
            put("verification_status", verificationStatus)
        }
        writableDatabase.insertOrThrow("data_sources", null, values)
    }

    fun saveMatchStatus(issue: String, matchNo: Int, status: String) {
        require(status in setOf("NORMAL", "POSTPONED", "CANCELLED", "ABANDONED", "SPECIAL_SETTLEMENT"))
        val values = ContentValues().apply { put("actual_status", status) }
        writableDatabase.update("matches", values, "issue=? AND match_no=?", arrayOf(issue, matchNo.toString()))
    }

    fun savedIssues(): List<String> {
        val result = mutableListOf<String>()
        readableDatabase.rawQuery("SELECT issue FROM issues ORDER BY updated_at DESC", null).use { c ->
            while (c.moveToNext()) result.add(c.getString(0))
        }
        return result
    }

    // ==================== v0.5 Prediction Versioning ====================

    fun savePredictionVersion(version: PredictionVersion, rows: List<PredictionVersionRow>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val v = ContentValues().apply {
                put("version_id", version.versionId)
                put("issue", version.issue)
                put("model_name", version.modelName)
                put("source_name", version.sourceName)
                put("source_url", version.sourceUrl)
                put("captured_at", version.capturedAt)
                put("sha256", version.sha256)
                put("grade", version.grade.name)
                put("audit_json", version.auditJson)
                put("created_at", version.createdAt)
            }
            db.insertOrThrow("prediction_versions", null, v)
            rows.forEach { row ->
                val rv = ContentValues().apply {
                    put("version_id", row.versionId)
                    put("issue", row.issue)
                    put("match_no", row.matchNo)
                    put("league", row.league)
                    put("home_team", row.homeTeam)
                    put("away_team", row.awayTeam)
                    put("kickoff_at", row.kickoffAt)
                    put("p_home", row.pH)
                    put("p_draw", row.pD)
                    put("p_away", row.pA)
                    row.marketHome?.let { put("market_home", it) }
                    row.marketDraw?.let { put("market_draw", it) }
                    row.marketAway?.let { put("market_away", it) }
                }
                db.insertOrThrow("prediction_version_rows", null, rv)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun listPredictionVersions(issue: String? = null, limit: Int = 50): List<PredictionVersion> {
        val rows = mutableListOf<PredictionVersion>()
        val where = if (issue != null) "issue=?" else null
        val args = if (issue != null) arrayOf(issue) else null
        val sql = "SELECT version_id, issue, model_name, source_name, source_url, captured_at, sha256, grade, audit_json, created_at FROM prediction_versions" +
            (if (issue != null) " WHERE issue=?" else "") +
            " ORDER BY created_at DESC LIMIT $limit"
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                rows += PredictionVersion(
                    versionId = c.getString(0), issue = c.getString(1),
                    modelName = c.getString(2), sourceName = c.getString(3),
                    sourceUrl = c.getString(4), capturedAt = c.getString(5),
                    sha256 = c.getString(6), grade = TrustGrade.valueOf(c.getString(7)),
                    auditJson = c.getString(8), createdAt = c.getString(9)
                )
            }
        }
        return rows
    }

    // ==================== v0.5 External prediction log ====================

    fun logExternalImport(
        sourceName: String, sourceUrl: String, format: String,
        freezeAt: String, issue: String?, sha256: String,
        grade: TrustGrade, findingsJson: String,
        rowsImported: Int, rowsRejected: Int
    ): Long {
        val values = ContentValues().apply {
            put("source_name", sourceName)
            put("source_url", sourceUrl)
            put("format", format)
            put("freeze_at", freezeAt)
            put("issue", issue)
            put("sha256", sha256)
            put("grade", grade.name)
            put("findings_json", findingsJson)
            put("rows_imported", rowsImported)
            put("rows_rejected", rowsRejected)
            put("created_at", System.currentTimeMillis().toString())
        }
        return writableDatabase.insertOrThrow("external_predictions", null, values)
    }

    // ==================== v0.5 Match mapping ====================

    fun saveMatchMapping(
        externalId: String, externalLeague: String?, externalHome: String,
        externalAway: String, externalKickoff: String?,
        sfc14Issue: String?, sfc14MatchNo: Int?, confidence: Int
    ) {
        val values = ContentValues().apply {
            put("external_id", externalId)
            put("external_league", externalLeague)
            put("external_home", externalHome)
            put("external_away", externalAway)
            put("external_kickoff", externalKickoff)
            put("sfc14_issue", sfc14Issue)
            put("sfc14_match_no", sfc14MatchNo)
            put("matched_at", System.currentTimeMillis().toString())
            put("confidence", confidence)
        }
        writableDatabase.insertWithOnConflict(
            "match_mapping", null, values, SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    // ==================== v0.6 Historical rounds ====================

    fun saveHistoricalRound(round: HistoricalRound) {
        require(round.matches.size == 14) { "历史期次必须恰好14场" }
        require(round.matches.map { it.matchNo }.sorted() == (1..14).toList()) { "场次号必须覆盖1至14" }
        val db = writableDatabase
        val now = System.currentTimeMillis().toString()
        db.beginTransaction()
        try {
            val roundValues = ContentValues().apply {
                put("issue", round.issue)
                put("freeze_at", round.freezeUtc)
                put("grade", round.grade.name)
                put("created_at", now)
            }
            db.insertWithOnConflict("rounds", null, roundValues, SQLiteDatabase.CONFLICT_REPLACE)

            round.matches.forEach { m ->
                val values = ContentValues().apply {
                    put("issue", round.issue)
                    put("match_no", m.matchNo)
                    put("league", m.league)
                    put("home_team", m.homeTeam)
                    put("away_team", m.awayTeam)
                    put("kickoff_at", m.kickoffUtc)
                    put("actual", m.actual)
                    m.homeGoals?.let { put("home_goals", it) }
                    m.awayGoals?.let { put("away_goals", it) }
                    m.marketHome?.let { put("market_home", it) }
                    m.marketDraw?.let { put("market_draw", it) }
                    m.marketAway?.let { put("market_away", it) }
                }
                db.insertWithOnConflict("round_matches", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun loadHistoricalRounds(): List<HistoricalRound> {
        val result = mutableListOf<HistoricalRound>()
        val meta = mutableMapOf<String, Pair<String, TrustGrade>>()
        readableDatabase.rawQuery("SELECT issue, freeze_at, grade FROM rounds ORDER BY issue", null).use { c ->
            while (c.moveToNext()) {
                meta[c.getString(0)] = c.getString(1) to runCatching { TrustGrade.valueOf(c.getString(2)) }
                    .getOrDefault(TrustGrade.D)
            }
        }
        meta.forEach { (issue, info) ->
            val matches = mutableListOf<RoundMatch>()
            readableDatabase.rawQuery(
                "SELECT match_no, league, home_team, away_team, kickoff_at, actual, home_goals, away_goals, market_home, market_draw, market_away " +
                    "FROM round_matches WHERE issue=? ORDER BY match_no",
                arrayOf(issue)
            ).use { c ->
                while (c.moveToNext()) {
                    matches += RoundMatch(
                        matchNo = c.getInt(0),
                        league = c.getString(1) ?: "",
                        homeTeam = c.getString(2),
                        awayTeam = c.getString(3),
                        kickoffUtc = c.getString(4),
                        actual = c.getString(5),
                        homeGoals = if (c.isNull(6)) null else c.getInt(6),
                        awayGoals = if (c.isNull(7)) null else c.getInt(7),
                        marketHome = if (c.isNull(8)) null else c.getDouble(8),
                        marketDraw = if (c.isNull(9)) null else c.getDouble(9),
                        marketAway = if (c.isNull(10)) null else c.getDouble(10)
                    )
                }
            }
            result += HistoricalRound(issue, info.first, matches, info.second)
        }
        return result
    }

    fun roundCount(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM rounds", null).use { c ->
        if (c.moveToFirst()) c.getInt(0) else 0
    }

    fun saveRoundBacktest(issue: String, modelName: String, line: IssueBacktest) {
        val values = ContentValues().apply {
            put("issue", issue)
            put("model_name", modelName)
            put("single_hits", line.singleHits)
            put("double_one_covered", if (line.doubleOneCovered) 1 else 0)
            put("double_two_covered", if (line.doubleTwoCovered) 1 else 0)
            put("expected_single_hits", line.expectedSingleHits)
            put("created_at", System.currentTimeMillis().toString())
        }
        writableDatabase.insertWithOnConflict("round_backtest", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun saveModelComparison(issue: String, modelName: String, p: ModelPrediction, brier: Double, logLoss: Double) {
        val values = ContentValues().apply {
            put("issue", issue)
            put("model_name", modelName)
            put("p_home", p.pH)
            put("p_draw", p.pD)
            put("p_away", p.pA)
            put("brier", brier)
            put("log_loss", logLoss)
            put("created_at", System.currentTimeMillis().toString())
        }
        writableDatabase.insertWithOnConflict("model_comparison", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun registerModel(model: PredictionModel, kind: String) {
        val values = ContentValues().apply {
            put("model_name", model.name)
            put("version", model.version)
            put("kind", kind)
            put("params_json", "{}")
            put("created_at", System.currentTimeMillis().toString())
        }
        writableDatabase.insertWithOnConflict("model_registry", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun modelRegistryLines(): List<String> {
        val out = mutableListOf<String>()
        readableDatabase.rawQuery("SELECT model_name, version, kind FROM model_registry ORDER BY model_name", null).use { c ->
            while (c.moveToNext()) out += "${c.getString(0)} ${c.getString(1)} (${c.getString(2)})"
        }
        return out
    }

    /**
     * Persist the whole v0.6 walk-forward report: one row per model+issue in
     * `round_backtest`, plus a summary of the model versions.
     */
    fun persistWalkForward(report: WalkForwardReport) {
        report.models.forEach { evaluation ->
            registerModelName(evaluation.modelName, evaluation.modelVersion)
            evaluation.report.issueResults.forEach { line ->
                saveRoundBacktest(line.issue, evaluation.modelName, line)
            }
        }
    }

    private fun registerModelName(name: String, version: String) {
        val values = ContentValues().apply {
            put("model_name", name)
            put("version", version)
            put("kind", "BUILTIN")
            put("params_json", "{}")
            put("created_at", System.currentTimeMillis().toString())
        }
        writableDatabase.insertWithOnConflict("model_registry", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // ==================== v0.8 model forecasts & double selection ====================

    /** Persist the raw per-match forecasts of one model (never overwrites another model's rows). */
    fun saveModelForecasts(modelName: String, rows: List<HistoricalForecast>) {
        require(modelName.isNotBlank()) { "模型名称不能为空" }
        if (rows.isEmpty()) return
        val db = writableDatabase
        val now = System.currentTimeMillis().toString()
        db.beginTransaction()
        try {
            rows.forEach { row ->
                val values = ContentValues().apply {
                    put("issue", row.issue)
                    put("model_name", modelName)
                    put("match_no", row.matchNo)
                    put("kickoff_at", row.kickoffAt)
                    put("captured_at", row.capturedAt)
                    put("p_home", row.pHome)
                    put("p_draw", row.pDraw)
                    put("p_away", row.pAway)
                    put("actual", row.actual)
                    put("actual_status", row.actualStatus)
                    put("created_at", now)
                }
                db.insertWithOnConflict("model_forecasts", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun loadModelForecasts(modelName: String, issue: String? = null): List<HistoricalForecast> {
        val result = mutableListOf<HistoricalForecast>()
        val sql = buildString {
            append("SELECT issue, match_no, kickoff_at, captured_at, p_home, p_draw, p_away, actual, actual_status ")
            append("FROM model_forecasts WHERE model_name=?")
            if (issue != null) append(" AND issue=?")
            append(" ORDER BY issue, match_no")
        }
        val args = if (issue != null) arrayOf(modelName, issue) else arrayOf(modelName)
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                result += HistoricalForecast(
                    issue = c.getString(0),
                    matchNo = c.getInt(1),
                    kickoffAt = c.getString(2),
                    capturedAt = c.getString(3),
                    pHome = c.getDouble(4),
                    pDraw = c.getDouble(5),
                    pAway = c.getDouble(6),
                    actual = c.getString(7),
                    actualStatus = c.getString(8)
                )
            }
        }
        return result
    }

    fun forecastModelNames(): List<String> {
        val out = mutableListOf<String>()
        readableDatabase.rawQuery(
            "SELECT DISTINCT model_name FROM model_forecasts ORDER BY model_name", null
        ).use { c -> while (c.moveToNext()) out += c.getString(0) }
        return out
    }

    fun latestForecastIssue(): String? {
        var result: String? = null
        readableDatabase.rawQuery(
            "SELECT issue FROM model_forecasts GROUP BY issue ORDER BY MAX(captured_at) DESC, issue DESC LIMIT 1",
            null
        ).use { c ->
            if (c.moveToFirst()) result = c.getString(0)
        }
        return result
    }

    fun saveSelectionPlan(issue: String, plans: List<SelectionPlan>, scores: List<MatchSelectionScore>) {
        require(issue.isNotBlank()) { "期号不能为空" }
        require(plans.size == 3) { "只允许三档方案：单选、1场双选、2场双选" }
        val db = writableDatabase
        val now = System.currentTimeMillis().toString()
        db.beginTransaction()
        try {
            plans.forEach { plan ->
                val values = ContentValues().apply {
                    put("issue", issue)
                    put("tier", plan.tier)
                    put("strategy", plan.strategy)
                    put("double_matches", plan.doubleMatches.joinToString(","))
                    put("combinations", plan.combinations)
                    put("cost_yuan", plan.costYuan)
                    put("baseline_coverage", plan.baselineFullCoverage)
                    put("full_coverage", plan.fullCoverageProbability)
                    put("coverage_lift", plan.coverageLift)
                    put("expected_hits", plan.expectedHits)
                    put("created_at", now)
                }
                db.insertWithOnConflict("selection_plans", null, values, SQLiteDatabase.CONFLICT_REPLACE)

                val pickByNo = plan.picks.associateBy { it.matchNo }
                scores.forEach { s ->
                    val pick = pickByNo.getValue(s.matchNo)
                    val row = ContentValues().apply {
                        put("issue", issue)
                        put("tier", plan.tier)
                        put("strategy", plan.strategy)
                        put("match_no", s.matchNo)
                        put("single_prob", s.singleProb)
                        put("double_prob", s.doubleProb)
                        put("ratio", s.ratio)
                        put("is_double", if (s.matchNo in plan.doubleMatches) 1 else 0)
                        put("selected", pick.selected.joinToString("+"))
                    }
                    db.insertWithOnConflict("selection_plan_rows", null, row, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun saveStrategyBenchmarks(reports: List<StrategyReport>) {
        if (reports.isEmpty()) return
        val db = writableDatabase
        val now = System.currentTimeMillis().toString()
        db.beginTransaction()
        try {
            reports.forEach { r ->
                val values = ContentValues().apply {
                    put("test_issue_count", r.issueCount)
                    put("strategy", r.strategy.code)
                    put("one_cover_count", r.oneFullCoverCount)
                    put("two_cover_count", r.twoFullCoverCount)
                    put("mean_single_hits", r.meanSingleHits)
                    put("mean_one_coverage", r.meanOneCoverage)
                    put("mean_two_coverage", r.meanTwoCoverage)
                    put("mean_baseline_coverage", r.meanBaselineCoverage)
                    put("created_at", now)
                }
                db.insertOrThrow("strategy_benchmark", null, values)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun strategyBenchmarkLines(limit: Int = 20): List<String> {
        val out = mutableListOf<String>()
        readableDatabase.rawQuery(
            "SELECT test_issue_count, strategy, one_cover_count, two_cover_count, mean_single_hits " +
                "FROM strategy_benchmark ORDER BY created_at DESC, id DESC LIMIT $limit",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out += "测试${c.getInt(0)}期 ${c.getString(1)}：4元覆盖${c.getInt(2)}次 8元覆盖${c.getInt(3)}次 场均命中${String.format(Locale.US, "%.2f", c.getDouble(4))}"
            }
        }
        return out
    }

    // ==================== v0.9 联网赔率 / 离线缓存 / 备份 ====================

    /**
     * Persist a fully validated feed. Refuses anything not [FeedParseResult.ok]
     * so partially parsed or unverified data can never enter the database.
     *
     * @return number of newly inserted odds history rows (exact duplicates skipped)
     */
    fun saveOddsFeedBatch(result: FeedParseResult): Int {
        require(result.ok) { "赔率批次未通过校验，拒绝写入数据库" }
        val meta = result.meta ?: throw IllegalArgumentException("赔率批次缺少来源元数据")
        require(result.rows.size == 14) { "赔率批次必须为完整14场" }
        val db = writableDatabase
        val now = System.currentTimeMillis().toString()
        db.beginTransaction()
        try {
            db.insertOrThrow("data_sources", null, ContentValues().apply {
                put("source_name", meta.sourceName)
                put("source_url", meta.sourceUrl)
                put("record_type", "ODDS_FEED")
                put("fetched_at", meta.capturedUtc)
                put("checksum", result.rawSha256)
                put("verification_status", if (result.grade == TrustGrade.A) "VERIFIED" else "UNVERIFIED")
            })

            var inserted = 0
            result.rows.forEach { row ->
                val existing = db.rawQuery(
                    "SELECT COUNT(*) FROM odds_history WHERE issue=? AND match_no=? AND source_name=? AND captured_at=?",
                    arrayOf(meta.issue, row.matchNo.toString(), meta.sourceName, meta.capturedUtc)
                ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
                if (existing == 0) {
                    val fair = row.fairProbabilities()
                    val raw = ShinDevig.rawImplied(listOf(row.homeOdds, row.drawOdds, row.awayOdds))
                    db.insertOrThrow("odds_history", null, ContentValues().apply {
                        put("issue", meta.issue)
                        put("match_no", row.matchNo)
                        put("source_name", meta.sourceName)
                        put("captured_at", meta.capturedUtc)
                        put("odds_home", row.homeOdds)
                        put("odds_draw", row.drawOdds)
                        put("odds_away", row.awayOdds)
                        put("implied_home", raw[0])
                        put("implied_draw", raw[1])
                        put("implied_away", raw[2])
                        put("shin_home", fair.first)
                        put("shin_draw", fair.second)
                        put("shin_away", fair.third)
                    })
                    inserted++
                }
                db.insertWithOnConflict("odds_match_meta", null, ContentValues().apply {
                    put("issue", meta.issue)
                    put("match_no", row.matchNo)
                    put("league", row.league)
                    put("home_team", row.home)
                    put("away_team", row.away)
                    put("kickoff_at", row.kickoffUtc)
                    put("source_name", meta.sourceName)
                    put("updated_at", now)
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }

            if (result.rawJson.isNotBlank()) {
                val entry = OfflineCache.build(
                    meta.issue, meta.capturedUtc, meta.sourceName, meta.sourceUrl,
                    result.grade, result.rawJson
                )
                saveOfflineCache(entry)
            }
            db.setTransactionSuccessful()
            return inserted
        } finally {
            db.endTransaction()
        }
    }

    fun loadOddsHistory(issue: String): Map<Int, List<OddsPoint>> {
        val result = linkedMapOf<Int, MutableList<OddsPoint>>()
        readableDatabase.rawQuery(
            "SELECT match_no, captured_at, odds_home, odds_draw, odds_away FROM odds_history " +
                "WHERE issue=? ORDER BY match_no, captured_at",
            arrayOf(issue)
        ).use { c ->
            while (c.moveToNext()) {
                result.getOrPut(c.getInt(0)) { mutableListOf() }
                    .add(OddsPoint(c.getString(1), c.getDouble(2), c.getDouble(3), c.getDouble(4)))
            }
        }
        return result
    }

    /** Loads odds history together with the kickoff times captured from the feed. */
    fun loadOddsHistoryReport(issue: String): OddsHistoryReport {
        val history = loadOddsHistory(issue)
        val kickoff = mutableMapOf<Int, String>()
        readableDatabase.rawQuery(
            "SELECT match_no, kickoff_at FROM odds_match_meta WHERE issue=?",
            arrayOf(issue)
        ).use { c ->
            while (c.moveToNext()) kickoff[c.getInt(0)] = c.getString(1)
        }
        if (kickoff.isEmpty()) {
            readableDatabase.rawQuery(
                "SELECT match_no, kickoff_at FROM matches WHERE issue=? AND kickoff_at IS NOT NULL AND kickoff_at<>''",
                arrayOf(issue)
            ).use { c ->
                while (c.moveToNext()) kickoff[c.getInt(0)] = c.getString(1)
            }
        }
        val missing = (1..14).filter { kickoff[it].isNullOrBlank() && history.containsKey(it) }
        val movements = history.keys.filter { !kickoff[it].isNullOrBlank() }
            .sorted().map { no ->
                OddsMovementAnalyzer.analyse(no, kickoff.getValue(no), history.getValue(no))
            }
        return OddsHistoryReport(
            issue, movements, missing,
            history.values.sumOf { it.size }
        )
    }

    fun saveOfflineCache(entry: OfflineCacheEntry) {
        require(OfflineCache.verify(entry)) { "离线缓存校验失败，拒绝写入" }
        writableDatabase.insertWithOnConflict("offline_cache", null, ContentValues().apply {
            put("issue", entry.issue)
            put("saved_at", entry.savedAtUtc)
            put("source_name", entry.sourceName)
            put("source_url", entry.sourceUrl)
            put("grade", entry.grade.name)
            put("sha256", entry.sha256)
            put("payload_json", entry.payloadJson)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun loadOfflineCache(issue: String): OfflineCacheEntry? {
        readableDatabase.rawQuery(
            "SELECT issue, saved_at, source_name, source_url, grade, sha256, payload_json " +
                "FROM offline_cache WHERE issue=?",
            arrayOf(issue)
        ).use { c ->
            if (!c.moveToFirst()) return null
            val grade = runCatching { TrustGrade.valueOf(c.getString(4)) }.getOrNull() ?: return null
            return OfflineCacheEntry(
                c.getString(0), c.getString(1), c.getString(2), c.getString(3),
                grade, c.getString(6), c.getString(5)
            )
        }
    }

    fun latestOfflineCacheIssue(): String? {
        readableDatabase.rawQuery(
            "SELECT issue FROM offline_cache ORDER BY saved_at DESC LIMIT 1", null
        ).use { c -> return if (c.moveToFirst()) c.getString(0) else null }
    }

    fun offlineCacheSummaries(limit: Int = 20): List<OfflineCacheSummary> {
        val out = mutableListOf<OfflineCacheSummary>()
        readableDatabase.rawQuery(
            "SELECT issue, saved_at, source_name, grade FROM offline_cache ORDER BY saved_at DESC LIMIT $limit",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val grade = runCatching { TrustGrade.valueOf(c.getString(3)) }.getOrNull() ?: TrustGrade.D
                out += OfflineCacheSummary(c.getString(0), c.getString(1), c.getString(2), grade)
            }
        }
        return out
    }

    fun allModelForecasts(): Map<String, List<HistoricalForecast>> =
        forecastModelNames().associateWith { loadModelForecasts(it) }

    fun recordBackup(
        kind: String,
        fileName: String,
        sha256: String,
        roundCount: Int,
        forecastCount: Int
    ) {
        require(kind in setOf("EXPORT", "IMPORT")) { "备份类型必须为EXPORT或IMPORT" }
        require(fileName.isNotBlank() && sha256.isNotBlank()) { "备份日志缺少文件名或SHA-256" }
        writableDatabase.insertOrThrow("backup_log", null, ContentValues().apply {
            put("kind", kind)
            put("file_name", fileName)
            put("sha256", sha256)
            put("round_count", roundCount)
            put("forecast_count", forecastCount)
            put("created_at", System.currentTimeMillis().toString())
        })
    }

    fun backupLogLines(limit: Int = 20): List<String> {
        val out = mutableListOf<String>()
        readableDatabase.rawQuery(
            "SELECT kind, file_name, sha256, round_count, forecast_count, created_at " +
                "FROM backup_log ORDER BY created_at DESC, id DESC LIMIT $limit",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out += "${c.getString(0)} ${c.getString(1)}：${c.getInt(3)}期/${c.getInt(4)}条 " +
                    "SHA=${c.getString(2).take(12)}… 时间=${c.getString(5)}"
            }
        }
        return out
    }
}
