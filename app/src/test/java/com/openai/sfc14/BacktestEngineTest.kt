package com.openai.sfc14

import org.junit.Assert.*
import org.junit.Test

class BacktestEngineTest {
    private fun oneIssue(issue: String = "T001", pHome: Double = 0.60, pDraw: Double = 0.25, pAway: Double = 0.15, actual: String = "3") = (1..14).map { n ->
        HistoricalForecast(
            issue = issue,
            matchNo = n,
            kickoffAt = "2026-10-10T15:00:00Z",
            capturedAt = "2026-10-10T10:00:00Z",
            pHome = pHome,
            pDraw = pDraw,
            pAway = pAway,
            actual = actual
        )
    }

    @Test fun perfectTopPickHasFourteenHits() {
        // Use one-hot probability so Brier = 0 exactly
        val report = BacktestEngine.run(oneIssue(pHome = 1.0, pDraw = 0.0, pAway = 0.0))
        assertEquals(14, report.issueResults.single().singleHits)
        assertEquals(1, report.issuesWith14)
        assertEquals(0.0, report.brierScore, 1e-12)
        assertTrue(report.doubleOneFullCoverCount == 1)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPredictionCapturedAfterKickoff() {
        BacktestEngine.run(oneIssue().map { it.copy(capturedAt = "2026-10-10T16:00:00Z") })
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMissingMatch() {
        BacktestEngine.run(oneIssue().dropLast(1))
    }

    /**
     * Special/abnormal rows are filtered out. We need another issue to keep
     * the total period valid (14 remaining rows). So build two issues where
     * one normal issue + one issue where the abnormal row is replaced by a
     * duplicate normal row (same issue, two rows with match_no=1 → fails the
     * dedup check), or simpler: build one issue where we skip the abnormal
     * row and still have 14 normal rows by adjusting match numbers.
     *
     * Actually the simplest way: test that a period with 13 normal + 1
     * SPECIAL_SETTLEMENT row is *rejected* because after filtering we have
     * only 13, which fails the "exactly 14 rows per issue" rule.
     */
    @Test(expected = IllegalArgumentException::class)
    fun periodWithSpecialSettlementRowIsRejected() {
        val rows = oneIssue().map {
            if (it.matchNo == 1) it.copy(actualStatus = "SPECIAL_SETTLEMENT") else it
        }
        // After filtering SPECIAL_SETTLEMENT out, only 13 rows remain for this issue → rejected
        BacktestEngine.run(rows)
    }
}
