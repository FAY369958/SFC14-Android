package com.openai.sfc14

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RenJiuTest {

    private fun matches(
        special: Map<Int, Triple<Double, Double, Double>> = emptyMap()
    ): List<MatchInput> = (1..14).map { no ->
        val p = special[no] ?: Triple(0.6, 0.3, 0.1)
        MatchInput(no, "H$no", "A$no", p.first, p.second, p.third)
    }

    @Test
    fun selectsExactlyNineAndFiveExcluded() {
        val selection = RenJiuPlanner.select(matches())
        assertEquals(9, selection.selected.size)
        assertEquals(5, selection.excluded.size)
        assertEquals((1..14).toSet(), (selection.selected + selection.excluded).map { it.matchNo }.toSet())
    }

    @Test
    fun highConfidenceMatchIsAlwaysSelected() {
        val selection = RenJiuPlanner.select(matches(mapOf(14 to Triple(0.9, 0.05, 0.05))))
        assertTrue(selection.selected.any { it.matchNo == 14 })
    }

    @Test
    fun threeTiersUseOnlyLegalCosts() {
        val plans = RenJiuPlanner.plans(matches())
        assertEquals(listOf(2, 4, 8, 16, 32), plans.map { it.costYuan })
        assertEquals(listOf(1, 2, 4, 8, 16), plans.map { it.combinations })
        plans.forEach { plan ->
            assertEquals(9, plan.picks.size)
            assertTrue(plan.doubleMatches.size <= 4)
            plan.doubleMatches.forEach { no ->
                val pick = plan.picks.first { it.matchNo == no }
                assertEquals(2, pick.selected.size)
            }
        }
    }

    @Test
    fun doubleIsChosenBySecondOutcomeRatio() {
        // Match 1 has the largest second/best ratio and must be the first double.
        val ms = matches(mapOf(1 to Triple(0.6, 0.35, 0.05), 2 to Triple(0.6, 0.2, 0.2)))
        val selection = RenJiuPlanner.select(ms)
        assertTrue(selection.selected.any { it.matchNo == 1 })
        val oneDouble = RenJiuPlanner.plans(ms)[1]
        assertTrue(1 in oneDouble.doubleMatches)
        val twoDoubles = RenJiuPlanner.plans(ms)[2]
        assertEquals(2, twoDoubles.doubleMatches.size)
        assertTrue(1 in twoDoubles.doubleMatches)
    }

    @Test
    fun coverageProbabilityIncreasesWithMoreDoubles() {
        val plans = RenJiuPlanner.plans(matches())
        assertTrue(plans[0].coveredProbability < plans[1].coveredProbability)
        assertTrue(plans[1].coveredProbability < plans[2].coveredProbability)
        plans.forEach { plan ->
            val product = plan.picks.fold(1.0) { acc, p -> acc * p.coveredProbability }
            assertEquals(product, plan.coveredProbability, 1e-12)
        }
    }

    @Test
    fun formatStatesNoGuarantee() {
        val selection = RenJiuPlanner.select(matches())
        val text = RenJiuPlanner.format(selection, RenJiuPlanner.plans(matches()))
        assertTrue(text.contains("任选九"))
        assertTrue(text.contains("不保证"))
        assertTrue(text.contains("百分之百"))
        assertTrue(text.contains("2元"))
        assertTrue(text.contains("8元"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonFourteenMatches() {
        val selection = RenJiuPlanner.select((1..13).map { MatchInput(it, "H$it", "A$it", 0.5, 0.3, 0.2) })
        assertEquals(9, selection.selected.size)
    }
}
