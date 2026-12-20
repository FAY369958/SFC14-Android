package com.openai.sfc14

import org.junit.Assert.*
import org.junit.Test

class SkellamModelTest {

    @Test fun distSumsToOne() {
        val d = SkellamModel.fullDistribution(1.5, 1.2, 8)
        assertEquals(1.0, d.sum(), 1e-9)
    }

    @Test fun homeHigherLambdaMakesPHomeDominant() {
        // Skellam(λH > λA) must favour P(D > 0) over P(D < 0)
        val skDist = SkellamModel.fullDistribution(2.0, 0.8, 10)
        val maxM = 10
        var skH = 0.0; var skD = 0.0; var skA = 0.0
        for (k in 0 until skDist.size) {
            val margin = k - maxM
            when { margin > 0 -> skH += skDist[k]; margin == 0 -> skD += skDist[k]; else -> skA += skDist[k] }
        }
        assertEquals(1.0, skH + skD + skA, 1e-9)
        assertTrue(skH > skA)
        assertTrue(skH > skD)
        // low-scoring fixture: draw mass should NOT be near zero
        val low = SkellamModel.fullDistribution(0.9, 0.9, 10)
        var lowD = 0.0
        for (k in 0 until low.size) if (k == 10) lowD = low[k]
        assertTrue(lowD > 0.1)
    }

    @Test fun skellamPmfIsFiniteAtZero() {
        // Skellam(1.35, 1.10) should have substantial draw mass.
        val pD = SkellamModel.skellamPmf(1.35, 1.10, 0)
        assertTrue(pD.isFinite() && pD > 0.0 && pD < 1.0)
    }

    @Test fun invalidLambdasRejected() {
        try {
            SkellamModel.skellamPmf(0.0, 1.0, 0)
            fail("λ<=0应被拒绝")
        } catch (_: IllegalArgumentException) {}
    }

    private fun history(count: Int, homeTeams: List<String>, awayTeams: List<String>): List<TrainingMatch> {
        require(homeTeams.size == awayTeams.size)
        return (0 until count).map { i ->
            val h = homeTeams[i % homeTeams.size]
            val a = awayTeams[i % awayTeams.size]
            TrainingMatch(
                league = "中超", homeTeam = h, awayTeam = a,
                kickoffUtc = "2026-01-${(i % 28 + 1).toString().padStart(2, '0')}T10:00:00Z",
                homeGoals = 2, awayGoals = 0, result = "3"
            )
        }
    }

    @Test fun fittedModelOutputsNormalisedTriple() {
        val model = SkellamModel(minMatchesForPrediction = 5)
        val teams = listOf("强队", "中强队", "中弱队", "弱队")
        val away = teams.reversed()
        model.fit(history(30, teams, away))
        val p = model.predict(MatchContext(1, "中超", "强队", "弱队", "2026-03-01T10:00:00Z"))!!
        assertEquals(1.0, p.pH + p.pD + p.pA, 1e-9)
        assertTrue(p.pH > p.pA)
    }

    @Test fun insuffientHistoryReturnsNull() {
        val model = SkellamModel(minMatchesForPrediction = 100)
        model.fit(history(30, listOf("A", "B", "C", "D"), listOf("X", "Y", "Z", "W")))
        assertNull(model.predict(MatchContext(1, "中超", "A", "B", "2026-03-01T10:00:00Z")))
    }
}

class BayesianAttackDefenceModelTest {

    private fun winMatch(h: String, a: String, hg: Int, ag: Int, day: Int) = TrainingMatch(
        league = "中超", homeTeam = h, awayTeam = a,
        kickoffUtc = "2026-01-${day.toString().padStart(2, '0')}T10:00:00Z",
        homeGoals = hg, awayGoals = ag,
        result = if (hg > ag) "3" else if (hg == ag) "1" else "0"
    )

    @Test fun learnsStrongTeamAsFavourite() {
        val model = BayesianAttackDefenceModel(minMatchesForPrediction = 1)
        val history = mutableListOf<TrainingMatch>()
        // 强队主场对弱队打 10 场全胜
        repeat(10) { i -> history += winMatch("强队", "弱队", 2, 0, day = 1 + i) }
        model.fit(history)
        val ctx = MatchContext(1, "中超", "强队", "弱队", "2026-02-10T10:00:00Z")
        val p = model.predict(ctx)!!
        assertEquals(1.0, p.pH + p.pD + p.pA, 1e-9)
        assertTrue(p.pH > p.pD && p.pH > p.pA)
    }

    @Test fun recentMatchesWeightedMoreHeavily() {
        val model = BayesianAttackDefenceModel(halfLifeDays = 5.0, minMatchesForPrediction = 1)
        // old: A beats B 10 times long ago
        val history = mutableListOf<TrainingMatch>()
        repeat(10) { i -> history += winMatch("A", "B", 2, 0, day = 1 + i) }
        // recent: B beats A 10 times recently
        repeat(10) { i -> history += winMatch("B", "A", 2, 0, day = 20 + i) }
        model.fit(history)
        // predict A vs B at neutral-ish (home): should favour B because recent wins dominate
        val p = model.predict(MatchContext(1, "中超", "B", "A", "2026-02-10T10:00:00Z"))!!
        assertTrue(p.pH > p.pA) // B=home, A=away
    }

    @Test fun noHistoryReturnsNull() {
        val model = BayesianAttackDefenceModel(minMatchesForPrediction = 1)
        model.fit(emptyList())
        assertNull(model.predict(MatchContext(1, "中超", "A", "B", "2026-02-01T10:00:00Z")))
    }
}

class CalibrationTest {

    @Test fun plattParametersNotExtreme() {
        // Construct synthetic pairs: model says 0.7 when it is correct 70% of the time.
        val pairs = (0 until 100).map { i ->
            val p = 0.5 + (i % 5) * 0.1 // 0.5, 0.6, 0.7, 0.8, 0.9
            val correct = p - 0.05 > Math.random()
            p to correct
        }
        val params = Calibration.fitPlatt(pairs)
        assertTrue(params.a.isFinite() && params.b.isFinite())
        val calibrated = Calibration.applyPlatt(0.75, params)
        assertTrue(calibrated in 0.01..0.99)
    }

    @Test fun isotonicIsMonotone() {
        // Synthetic points where higher confidence = higher accuracy.
        val pairs = listOf(
            0.5 to false, 0.5 to true, 0.55 to false, 0.55 to true,
            0.6 to true, 0.6 to true, 0.65 to true, 0.7 to true,
            0.75 to true, 0.8 to true, 0.85 to true, 0.9 to true
        )
        val remap = Calibration.fitIsotonic(pairs)
        for (i in 1 until remap.size) {
            assertTrue(remap[i].first >= remap[i - 1].first) // x non-decreasing
            assertTrue(remap[i].second >= remap[i - 1].second) // y non-decreasing
        }
    }

    @Test fun interpolationRespectsBounds() {
        val remap = listOf(0.5 to 0.3, 0.7 to 0.6, 0.9 to 0.85)
        assertEquals(0.3, Calibration.interpolateIsotonic(remap, 0.4), 1e-9)
        assertEquals(0.85, Calibration.interpolateIsotonic(remap, 1.0), 1e-9)
        // 0.55 is 0.25 of the way from (0.5, 0.3) to (0.7, 0.6): 0.3 + 0.25·0.3 = 0.375
        assertEquals(0.375, Calibration.interpolateIsotonic(remap, 0.55), 1e-9)
    }

    @Test fun outcomePlattBuildsAndCalibrates() {
        val rows = (0 until 20).map { i ->
            val roll = i % 3
            CalibrationRow(
                pH = if (roll == 0) 0.6 else 0.2,
                pD = if (roll == 1) 0.5 else 0.2,
                pA = if (roll == 2) 0.6 else 0.2,
                actual = listOf("3", "1", "0")[roll]
            )
        }
        val cal = OutcomePlattCalibrator.build(rows)
        val calibrated = cal.calibrate(ModelPrediction(0.6, 0.25, 0.15))
        assertEquals(1.0, calibrated.pH + calibrated.pD + calibrated.pA, 1e-9)
        assertTrue(calibrated.pH > 0.0 && calibrated.pH < 1.0)
    }
}

class EnsembleTest {

    private fun syntheticRounds(n: Int): List<HistoricalRound> {
        return (1..n).map { i ->
            HistoricalRound(
                issue = "S${i.toString().padStart(3, '0')}",
                freezeUtc = "2026-01-${(i + 10).toString().padStart(2, '0')}T08:00:00Z",
                matches = (1..14).map { no ->
                    val result = listOf("3", "1", "0")[no % 3]
                    RoundMatch(
                        matchNo = no, league = "中超",
                        homeTeam = "H${no}", awayTeam = "A${no}",
                        kickoffUtc = "2026-01-${(i + 10).toString().padStart(2, '0')}T10:00:00Z",
                        actual = result, homeGoals = if (result == "3") 2 else 0, awayGoals = if (result == "0") 2 else 0,
                        marketHome = 2.10, marketDraw = 3.30, marketAway = 3.60
                    )
                }
            )
        }
    }

    @Test fun linearEnsembleCompletesWalkForward() {
        val rounds = syntheticRounds(4)
        val members = listOf<PredictionModel>(MarketModel(), PoissonModel(), EloModel())
        val ensemble = LinearWeightedEnsemble(members)
        val report = WalkForwardEngine.run(rounds, listOf(ensemble), warmupRounds = 1)
        assertEquals(3, report.evaluatedRounds)
        val single = report.models.single()
        assertTrue(single.report.brierScore.isFinite() && single.report.brierScore > 0.0)
        assertEquals(42, single.report.matchCount) // 3 rounds × 14
    }

    @Test fun externalPredictorLoadsCsv() {
        val csv = """
issue,match_no,p_home,p_draw,p_away
E001,1,0.60,0.25,0.15
E001,2,0.45,0.30,0.25
E001,3,0.35,0.25,0.40
E001,4,0.55,0.20,0.25
""".trimIndent()
        val predictor = ExternalMlPredictor.fromCsv(csv, "xgboost_test", "v1")
        assertEquals("xgboost_test", predictor.name)
        val p = predictor.predict(MatchContext(1, "中超", "A", "B", "2026-02-01T10:00:00Z", externalIssue = "E001"))!!
        assertEquals(1.0, p.pH + p.pD + p.pA, 1e-9)
        assertTrue(p.pH > p.pD && p.pH > p.pA)
    }

    @Test fun externalPredictorMissingIssueReturnsNull() {
        val csv = "issue,match_no,p_home,p_draw,p_away\nE001,1,0.60,0.25,0.15\n"
        val predictor = ExternalMlPredictor.fromCsv(csv, "x", "y")
        assertNull(predictor.predict(MatchContext(1, "中超", "A", "B", "2026-02-01T10:00:00Z", externalIssue = "E999")))
        assertNull(predictor.predict(MatchContext(1, "中超", "A", "B", "2026-02-01T10:00:00Z")))
    }
}
