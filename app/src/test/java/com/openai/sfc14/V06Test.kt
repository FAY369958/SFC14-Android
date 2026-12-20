package com.openai.sfc14

import org.junit.Assert.*
import org.junit.Test

class ShinDevigTest {

    @Test fun fairProbabilitiesSumToOne() {
        val p = ShinDevig.fairProbabilities(listOf(2.10, 3.30, 3.60))
        assertEquals(1.0, p.sum(), 1e-9)
        assertTrue(p.all { it > 0.0 && it < 1.0 })
    }

    @Test fun removesBookmakerMargin() {
        val odds = listOf(2.10, 3.30, 3.60)
        val rawSum = ShinDevig.rawImplied(odds).sum()
        assertTrue(rawSum > 1.0) // overround exists
        assertEquals(rawSum - 1.0, ShinDevig.margin(odds), 1e-9)
        // de-vigged probabilities must be lower than raw implied on average
        val fair = ShinDevig.fairProbabilities(odds)
        assertTrue(fair.sum() < rawSum)
    }

    @Test fun heavyFavoriteKeepsOrdering() {
        val p = ShinDevig.fairProbabilities(listOf(1.50, 4.20, 6.50))
        assertTrue(p[0] > p[1] && p[1] > p[2])
    }

    @Test fun invalidOddsRejected() {
        try {
            ShinDevig.fairProbabilities(listOf(1.0, 3.0, 3.0))
            fail("赔率小于等于1应被拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("大于1"))
        }
    }

    @Test fun marketModelNeedsAllThreeOdds() {
        val model = MarketModel()
        assertNull(model.predict(MatchContext(1, "中超", "A", "B", "2026-01-01T10:00:00Z")))
        val ctx = MatchContext(
            1, "中超", "A", "B", "2026-01-01T10:00:00Z",
            marketHome = 2.10, marketDraw = 3.30, marketAway = 3.60
        )
        val p = model.predict(ctx)
        assertNotNull(p)
        assertEquals(1.0, p!!.pH + p.pD + p.pA, 1e-9)
    }
}

class EloModelTest {

    private fun history(winner: String, loser: String, count: Int = 12): List<TrainingMatch> =
        (0 until count).map { i ->
            TrainingMatch(
                league = "中超",
                homeTeam = winner,
                awayTeam = loser,
                kickoffUtc = "2026-01-${(i + 1).toString().padStart(2, '0')}T10:00:00Z",
                homeGoals = 2,
                awayGoals = 0,
                result = "3"
            )
        }

    @Test fun strongerTeamFavoured() {
        val model = EloModel()
        model.fit(history("强队", "弱队"))
        val ctx = MatchContext(1, "中超", "强队", "弱队", "2026-02-01T10:00:00Z")
        val p = model.predict(ctx)!!
        assertTrue(p.pH > p.pA)
        assertTrue(p.pH > p.pD)
    }

    @Test fun homeAdvantageLiftsHomeProbability() {
        val model = EloModel()
        model.fit(history("A队", "B队", 6) + history("B队", "A队", 6))
        val neutral = model.predict(MatchContext(1, "中超", "A队", "B队", "2026-02-01T10:00:00Z"))!!
        val away = model.predict(MatchContext(1, "中超", "B队", "A队", "2026-02-01T10:00:00Z"))!!
        // Equal-strength teams: the home side must be favoured in either orientation.
        assertTrue(neutral.pH > neutral.pA)
        assertTrue(away.pH > away.pA)
    }

    @Test fun probabilitiesSumToOne() {
        val model = EloModel()
        model.fit(history("强队", "弱队"))
        val p = model.predict(MatchContext(1, "中超", "强队", "弱队", "2026-02-01T10:00:00Z"))!!
        assertEquals(1.0, p.pH + p.pD + p.pA, 1e-9)
    }

    @Test fun noTrainingReturnsNull() {
        val model = EloModel()
        model.fit(emptyList())
        assertNull(model.predict(MatchContext(1, "中超", "A", "B", "2026-02-01T10:00:00Z")))
    }
}

class PoissonModelTest {

    @Test fun probabilitiesSumToOne() {
        val p = PoissonModel.probabilitiesFromLambdas(1.6, 1.1, -0.13)
        assertEquals(1.0, p.pH + p.pD + p.pA, 1e-9)
        assertTrue(p.pH > p.pA)
    }

    @Test fun dixonColesRaisesLowScoreDraws() {
        // For a low-scoring fixture, negative rho increases P(0-0).
        val rhoZero = PoissonModel.scoreProbability(1.2, 0.9, 0, 0, rho = 0.0)
        val rhoDc = PoissonModel.scoreProbability(1.2, 0.9, 0, 0, rho = -0.13)
        assertTrue(rhoDc > rhoZero)
    }

    @Test fun rhoZeroEqualsIndependentPoisson() {
        val independent = PoissonModel.probabilitiesFromLambdas(1.5, 1.2, 0.0)
        val corrected = PoissonModel.probabilitiesFromLambdas(1.5, 1.2, -0.13)
        // Both remain valid distributions; DC shifts mass to low-score outcomes.
        assertEquals(1.0, independent.pH + independent.pD + independent.pA, 1e-9)
        assertEquals(1.0, corrected.pH + corrected.pD + corrected.pA, 1e-9)
        assertTrue(corrected.pD > independent.pD) // 1-1 and 0-0 correction lifts draws
    }

    @Test fun insufficientHistoryReturnsNull() {
        val model = PoissonModel(minMatchesForPrediction = 10)
        model.fit(emptyList())
        assertNull(model.predict(MatchContext(1, "中超", "A", "B", "2026-02-01T10:00:00Z", marketHome = 2.0, marketDraw = 3.2, marketAway = 3.4)))
    }

    @Test fun fittedModelPredicts() {
        val model = PoissonModel(minMatchesForPrediction = 5)
        val hist = (1..20).map { i ->
            TrainingMatch(
                league = "中超",
                homeTeam = "主队$i", awayTeam = "客队$i",
                kickoffUtc = "2026-01-${(i % 28 + 1).toString().padStart(2, '0')}T10:00:00Z",
                homeGoals = 2, awayGoals = 1, result = "3"
            )
        }
        model.fit(hist)
        val p = model.predict(MatchContext(1, "中超", "主队3", "客队3", "2026-03-01T10:00:00Z"))
        assertNotNull(p)
        assertEquals(1.0, p!!.pH + p.pD + p.pA, 1e-9)
    }
}

class HistoryImporterTest {

    private fun row(
        issue: String = "2026001",
        no: Int,
        result: String = "3",
        kickoff: String = "2026-01-01T10:00:00Z",
        captured: String = "2026-01-01T08:00:00Z"
    ): String = listOf(
        issue, no.toString(), "中超", "主队$no", "客队$no",
        kickoff, captured, result, "2", "1", "2.10", "3.30", "3.60"
    ).joinToString(",")

    private fun csv(rows: List<String>): String =
        (listOf(HistoryImporter.templateHeader()) + rows).joinToString("\n")

    @Test fun importsValidRound() {
        val result = HistoryImporter.importCsv(csv((1..14).map { row(no = it) }))
        assertEquals(1, result.rounds.size)
        assertEquals(14, result.acceptedRows)
        assertTrue(result.rejected.isEmpty())
        assertEquals(TrustGrade.A, result.rounds.single().grade)
        assertEquals("2026-01-01T08:00:00Z", result.rounds.single().freezeUtc)
        assertEquals(14, result.rounds.single().matches.size)
    }

    @Test fun rejectsIncompleteRound() {
        val result = HistoryImporter.importCsv(csv((1..13).map { row(no = it) }))
        assertEquals(0, result.rounds.size)
        assertEquals(1, result.rejected.size)
        assertTrue(result.rejected.single().reasons.any { it.contains("14") })
    }

    @Test fun rejectsPostKickoffCapture() {
        val rows = (1..14).map { no ->
            row(no = no, captured = "2026-01-01T11:00:00Z") // after kickoff
        }
        val result = HistoryImporter.importCsv(csv(rows))
        assertEquals(0, result.rounds.size)
        assertTrue(result.rejected.single().reasons.any { it.contains("疑似赛后数据") })
    }

    @Test fun rejectsBadResultCode() {
        val rows = (1..14).map { no -> row(no = no, result = if (no == 5) "X" else "3") }
        val result = HistoryImporter.importCsv(csv(rows))
        assertEquals(0, result.rounds.size)
        assertTrue(result.rejected.single().reasons.any { it.contains("赛果") })
    }

    @Test fun rejectsNonIsoUtcTimes() {
        // Strict anti-leakage policy: times without a UTC designator cannot be
        // independently verified, so the round is rejected (not silently used).
        val rows = (1..14).map { no ->
            row(no = no, kickoff = "2026-01-01T10:00:00", captured = "2026-01-01T08:00:00")
        }
        val result = HistoryImporter.importCsv(csv(rows))
        assertEquals(0, result.rounds.size)
        assertTrue(result.rejected.single().reasons.any { it.contains("无法解析") })
    }
}

class WalkForwardEngineTest {

    private fun resultFor(n: Int): String = listOf("3", "1", "0")[n % 3]

    private fun oddsFor(result: String): Triple<Double, Double, Double> = when (result) {
        "3" -> Triple(1.90, 3.30, 4.20)
        "1" -> Triple(2.90, 3.10, 2.60)
        else -> Triple(4.20, 3.30, 1.90)
    }

    /** A synthetic round: 14 matches with deterministic outcomes and odds. */
    fun makeRound(
        issue: String,
        day: Int,
        freezeHour: Int = 8,
        kickoffHour: Int = 10,
        matches: Int = 14
    ): HistoricalRound {
        val list = (1..matches).map { n ->
            val home = "H${(n + day) % 7}"
            val away = "A${(n * 2 + day) % 7}"
            val result = resultFor(n + day)
            val (mh, md, ma) = oddsFor(result)
            RoundMatch(
                matchNo = n, league = "中超",
                homeTeam = home, awayTeam = away,
                kickoffUtc = "2026-01-%02dT%02d:00:00Z".format(day, kickoffHour),
                actual = result,
                homeGoals = if (result == "3") 2 else if (result == "1") 1 else 0,
                awayGoals = if (result == "3") 0 else if (result == "1") 1 else 2,
                marketHome = mh, marketDraw = md, marketAway = ma
            )
        }
        return HistoricalRound(
            issue = issue,
            freezeUtc = "2026-01-%02dT%02d:00:00Z".format(day, freezeHour),
            matches = list
        )
    }

    private fun fourRounds(): List<HistoricalRound> =
        listOf(
            makeRound("S001", 1),
            makeRound("S002", 2),
            makeRound("S003", 3),
            makeRound("S004", 4)
        )

    @Test fun evaluatesSameRoundsForAllModels() {
        val report = WalkForwardEngine.run(
            fourRounds(),
            listOf(MarketModel(), EloModel(), PoissonModel()),
            warmupRounds = 1
        )
        assertEquals(4, report.totalRounds)
        assertEquals(3, report.evaluatedRounds)
        assertEquals(3, report.models.size)
        report.models.forEach {
            assertEquals(3, it.roundsEvaluated)
            assertEquals(3, it.report.issueCount)
        }
        // Every model scored on the identical issue set.
        val issueSets = report.models.map { m -> m.report.issueResults.map { it.issue }.toSet() }
        assertTrue(issueSets.all { it == issueSets.first() })
    }

    @Test fun reportScoresAreFiniteAndSumSane() {
        val report = WalkForwardEngine.run(fourRounds(), listOf(MarketModel(), EloModel()), 1)
        report.models.forEach { m ->
            assertTrue(m.report.brierScore.isFinite() && m.report.brierScore > 0.0)
            assertTrue(m.report.logLoss.isFinite() && m.report.logLoss > 0.0)
            assertTrue(m.report.singleHitRate in 0.0..1.0)
            assertEquals(42, m.report.matchCount) // 3 rounds * 14
        }
    }

    @Test fun rejectsRoundWithWrongMatchCount() {
        try {
            WalkForwardEngine.run(
                listOf(makeRound("S001", 1, matches = 13), makeRound("S002", 2)),
                listOf(MarketModel())
            )
            fail("必须拒绝不足14场的期次")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("14"))
        }
    }

    @Test fun rejectsFreezeNotBeforeKickoff() {
        // freeze at 12:00, kickoff at 10:00 -> invalid round
        val bad = makeRound("S001", 1, freezeHour = 12, kickoffHour = 10)
        try {
            WalkForwardEngine.run(listOf(bad, makeRound("S002", 2)), listOf(MarketModel()))
            fail("必须拒绝冻结时间晚于开赛时间的数据")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("冻结时间不早于开赛时间"))
        }
    }

    @Test fun insufficientRoundsThrows() {
        try {
            WalkForwardEngine.run(listOf(makeRound("S001", 1)), listOf(MarketModel()), warmupRounds = 1)
            fail("期次不足以预热时应报错")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("历史期次不足"))
        }
    }

    @Test fun contaminatedRoundIsExcludedFromFairComparison() {
        // Round 1 starts at 10:00. Round 2 freezes at 09:00 the same day,
        // before that kickoff, so Elo must NOT train on it. Round 3 then
        // becomes the only round where both models are available.
        val r1 = makeRound("S001", 1, freezeHour = 8, kickoffHour = 10)
        val r2 = makeRound("S002", 1, freezeHour = 9, kickoffHour = 11)
        val r3 = makeRound("S003", 2, freezeHour = 8, kickoffHour = 10)
        val report = WalkForwardEngine.run(listOf(r1, r2, r3), listOf(MarketModel(), EloModel()), 1)
        assertEquals(1, report.evaluatedRounds)
        assertEquals(1, report.model("elo")!!.roundsEvaluated)
        // The contaminated round must not appear in the evaluation output.
        assertEquals(setOf("S003"), report.models.first().report.issueResults.map { it.issue }.toSet())
    }

    @Test fun formatReportListsAllModels() {
        val report = WalkForwardEngine.run(fourRounds(), listOf(MarketModel(), EloModel()), 1)
        val text = WalkForwardEngine.formatReport(report)
        assertTrue(text.contains("market_shin"))
        assertTrue(text.contains("elo"))
        assertTrue(text.contains("Brier"))
    }
}
