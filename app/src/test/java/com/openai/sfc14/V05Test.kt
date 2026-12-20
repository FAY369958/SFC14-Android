package com.openai.sfc14

import org.junit.Assert.*
import org.junit.Test

class HashingTest {
    @Test fun sha256MatchesKnownVector() {
        // empty-string SHA-256 is well-known
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            Hashing.sha256Hex("")
        )
    }

    @Test fun sha256IsDeterministic() {
        val text = "issue=2026001|match01:home|0.5,0.3,0.2"
        val a = Hashing.sha256Hex(text)
        val b = Hashing.sha256Hex(text)
        assertEquals(a, b)
        assertTrue(a.length == 64)
    }

    @Test fun predictionSnapshotHashChangesWithProbs() {
        // predictionSnapshotHash requires all 14 matches
        val kicks = (1..14).associateWith { "2026-10-10T15:00:00Z" }
        val p1 = (1..14).associateWith { Triple(0.6, 0.25, 0.15) }
        val p2 = (1..14).associateWith { Triple(0.5, 0.3, 0.2) }
        val h1 = Hashing.predictionSnapshotHash("2026001", kicks, "2026-10-10T10:00:00Z", p1)
        val h2 = Hashing.predictionSnapshotHash("2026001", kicks, "2026-10-10T10:00:00Z", p2)
        assertNotEquals(h1, h2)
    }

    @Test fun forecastRowHashIsRowSpecific() {
        val h1 = Hashing.forecastRowHash("2026001", 1, "上海申花", "北京国安", "2026-10-10T15:00:00Z", "2026-10-10T10:00:00Z", 0.6, 0.25, 0.15)
        val h2 = Hashing.forecastRowHash("2026001", 2, "广州恒大", "山东鲁能", "2026-10-10T15:00:00Z", "2026-10-10T10:00:00Z", 0.5, 0.3, 0.2)
        assertNotEquals(h1, h2)
        assertEquals(64, h1.length)
    }
}

class TeamNameNormalizerTest {
    @Test fun stripsCommonSuffixes() {
        assertEquals("上海申花", TeamNameNormalizer.normalize("上海申花足球俱乐部"))
        assertEquals("上海申花", TeamNameNormalizer.normalize("上海申花队"))
        assertEquals("北京国安", TeamNameNormalizer.normalize("北京中赫国安"))
        assertEquals("广州队", TeamNameNormalizer.normalize("广州恒大淘宝队"))
    }

    @Test fun matchesDespiteNoise() {
        assertTrue(TeamNameNormalizer.looksLikeSameTeam("上海申花", "上海申花足球俱乐部"))
        assertTrue(TeamNameNormalizer.looksLikeSameTeam("北京国安", "北京中赫国安"))
        assertFalse(TeamNameNormalizer.looksLikeSameTeam("上海申花", "上海上港"))
    }

    @Test fun blankInputReturnsFalse() {
        assertFalse(TeamNameNormalizer.looksLikeSameTeam("", "上海申花"))
        assertFalse(TeamNameNormalizer.looksLikeSameTeam("上海申花", ""))
    }
}

class DataAuditorTest {
    private val goodKickoff = "2026-10-10T15:00:00Z"
    private val goodCaptured = "2026-10-10T10:00:00Z"
    private val probs = Triple(0.6, 0.25, 0.15)

    @Test fun perfectRowGetsGradeA() {
        val r = DataAuditor.auditRow(goodKickoff, goodCaptured, probs)
        assertEquals(TrustGrade.A, r.grade)
        assertTrue(r.okForBacktest)
        assertTrue(r.okForPrediction)
    }

    @Test fun capturedAfterKickoffIsHardReject() {
        val r = DataAuditor.auditRow(
            kickoffUtc = goodKickoff,
            capturedUtc = "2026-10-10T16:00:00Z",
            probabilities = probs
        )
        assertEquals(TrustGrade.D, r.grade)
        assertFalse(r.okForBacktest)
        assertTrue(r.findings.any { it.code == "CAPTURED_AFTER_KICKOFF" })
    }

    @Test fun nonUtcTimeDowngrades() {
        val r = DataAuditor.auditRow(
            kickoffUtc = "2026-10-10T15:00:00",   // no Z
            capturedUtc = goodCaptured,
            probabilities = probs
        )
        // still ok but grade lowered
        assertTrue(r.grade.ordinal >= TrustGrade.B.ordinal)
    }

    @Test fun probabilitySumNotOneInfoOnly() {
        val r = DataAuditor.auditRow(goodKickoff, goodCaptured, Triple(60.0, 25.0, 15.0))
        assertTrue(r.findings.any { it.code == "PROB_NOT_NORMALISED" })
    }

    @Test fun badProbIsHardReject() {
        val r = DataAuditor.auditRow(goodKickoff, goodCaptured, Triple(Double.NaN, 0.25, 0.15))
        assertEquals(TrustGrade.D, r.grade)
    }

    @Test fun checksumMismatchHardRejects() {
        val r = DataAuditor.auditRow(
            kickoffUtc = goodKickoff, capturedUtc = goodCaptured,
            probabilities = probs,
            checksum = "deadbeef", recomputedChecksum = "cafebabe"
        )
        assertEquals(TrustGrade.D, r.grade)
        assertTrue(r.findings.any { it.code == "CHECKSUM_MISMATCH" })
    }

    @Test fun rowWithKnownActualMatchingTopPickDowngrades() {
        val r = DataAuditor.auditRow(
            kickoffUtc = goodKickoff, capturedUtc = goodCaptured,
            probabilities = Triple(0.9, 0.05, 0.05),
            actual = "3"
        )
        assertTrue(r.findings.any { it.code == "TOP_PICK_MATCHES_ACTUAL" })
    }
}

class ExternalPredictionImporterTest {

    private val validHeader = listOf(
        "issue", "match_no", "home_team", "away_team",
        "kickoff_at", "captured_at", "p_home", "p_draw", "p_away",
        "league"
    ).joinToString(",")

    private fun goodRow(issue: String, no: Int): String {
        val home = "主队$no"
        val away = "客队$no"
        val kickoff = "2026-10-10T15:00:00Z"
        val captured = "2026-10-10T10:00:00Z"
        val league = "中超"
        val (ph, pd, pa) = Triple(0.60, 0.25, 0.15)
        return listOf(issue, no.toString(), home, away, kickoff, captured, ph.toString(), pd.toString(), pa.toString(), league).joinToString(",")
    }

    private fun buildCsv(issue: String, rowsCount: Int = 14, badRowIdx: Int? = null): String {
        val rows = (1..rowsCount).map { n ->
            if (badRowIdx != null && n == badRowIdx) {
                // swap kickoff and captured → captured after kickoff
                val base = goodRow(issue, n).split(",")
                val (a, b) = base[4] to base[5]
                val swap = base.toMutableList()
                swap[4] = b; swap[5] = a
                swap.joinToString(",")
            } else {
                goodRow(issue, n)
            }
        }
        return (listOf(validHeader) + rows).joinToString("\n")
    }

    @Test fun importsValid14RowCsv() {
        val batch = ExternalPredictionImporter.importCsv(
            buildCsv("2026001"),
            sourceName = "测试源",
            sourceUrl = "https://example.test/forecast"
        )
        assertEquals("2026001", batch.issue)
        assertEquals(14, batch.rows.size)
        assertEquals(14, batch.rowsImported)
        assertEquals(0, batch.rowsRejected)
        assertEquals(TrustGrade.A, batch.grade)
        assertTrue(batch.okForBacktest)
        assertEquals(64, batch.sha256.length)
    }

    @Test fun rejectsBatchWithMixedIssues() {
        val rows = (1..14).map { n ->
            val issue = if (n <= 7) "2026001" else "2026002"
            goodRow(issue, n)
        }
        val csv = (listOf(validHeader) + rows).joinToString("\n")
        try {
            ExternalPredictionImporter.importCsv(csv, "s", "https://x")
            fail("应该拒绝跨期导入")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("一个体彩期号"))
        }
    }

    @Test fun rejectsLessThan14Rows() {
        val csv = buildCsv("2026001", rowsCount = 13)
        try {
            ExternalPredictionImporter.importCsv(csv, "s", "https://x")
            fail("应该拒绝不足14场")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("1至14场"))
        }
    }

    @Test fun rowCapturedAfterKickoffIsRejected() {
        val csv = buildCsv("2026001", badRowIdx = 7)
        val batch = ExternalPredictionImporter.importCsv(csv, "s", "https://x")
        // grade downgraded to D because that row is HARD_REJECT
        assertEquals(TrustGrade.D, batch.grade)
        assertEquals(1, batch.rowsRejected)
        assertFalse(batch.okForBacktest)
    }

    @Test fun buildsVersionSnapshot() {
        val batch = ExternalPredictionImporter.importCsv(buildCsv("2026001"), "s", "https://x")
        val (v, rows) = ExternalPredictionImporter.buildPredictionVersion(batch)
        assertEquals(batch.issue, v.issue)
        assertEquals(batch.grade, v.grade)
        assertEquals(14, rows.size)
        rows.forEach { assertEquals(v.versionId, it.versionId) }
    }

    // ----- JSON tests -----

    @Test fun importsValid14RowJson() {
        val meta = """{"source_name":"JSON测试","source_url":"https://test/forecast.json","freeze_at":"2026-10-10T10:00:00Z","issue":"2026002"}"""
        val rowObj = { n: Int ->
            """{"match_no":$n,"league":"英超","home_team":"主队$n","away_team":"客队$n","kickoff_at":"2026-10-10T15:00:00Z","captured_at":"2026-10-10T10:00:00Z","p_home":0.55,"p_draw":0.30,"p_away":0.15}"""
        }
        val rowsJson = (1..14).map { rowObj(it) }.joinToString(",")
        val json = """{"metadata":$meta,"rows":[$rowsJson]}"""
        val batch = ExternalPredictionImporter.importJson(json)
        assertEquals("2026002", batch.issue)
        assertEquals(14, batch.rows.size)
        assertEquals(TrustGrade.A, batch.grade)
        assertTrue(batch.okForBacktest)
    }

    @Test fun missingColumnsTriggerHelpfulError() {
        val badHeader = listOf("issue", "match_no", "home_team", "away_team").joinToString(",")
        val csv = (listOf(badHeader, "2026001,1,h,a,0.5,0.3,0.2")).joinToString("\n")
        try {
            ExternalPredictionImporter.importCsv(csv, "s", "https://x")
            fail("应该拒绝缺少列")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("缺少必需列"))
        }
    }
}

class PredictionVersionTest {
    @Test fun gradeMatchesAudit() {
        val v = PredictionVersion(
            versionId = "v1", issue = "2026001", modelName = "elo",
            sourceName = null, sourceUrl = null,
            capturedAt = "2026-10-10T10:00:00Z",
            sha256 = "abc", grade = TrustGrade.A, auditJson = "{}",
            createdAt = "1"
        )
        assertEquals(TrustGrade.A, v.grade)
        assertTrue(v.okForBacktest)
    }
}
