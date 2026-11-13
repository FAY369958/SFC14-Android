package com.sfc14.app

import kotlin.math.abs

data class EnsembleTrainingRow(
    val components: Sfc14ModelProbabilities,
    val actual: String
)

data class EnsembleWeightFit(
    val weights: Map<String, Double>,
    val sampleCount: Int,
    val applied: Boolean
)

/**
 * Learns non-negative model weights on earlier, frozen pre-kickoff forecasts.
 * The objective combines multiclass log loss with a top-pick margin penalty.
 * It only learns from earlier settled snapshots, never the issue being forecast.
 */
object EnsembleWeightTrainer {
    private const val MIN_ROWS = 100
    private const val ITERATIONS = 1200
    private const val LEARNING_RATE = 0.035
    private const val SHRINKAGE = 0.03
    private const val TOP_PICK_MARGIN = 0.025
    private const val TOP_PICK_WEIGHT = 0.25

    fun fit(rows: List<EnsembleTrainingRow>): EnsembleWeightFit {
        if (rows.size < MIN_ROWS) return EnsembleWeightFit(emptyMap(), rows.size, false)
        val names = rows.flatMap { it.components.keys }.distinct()
            .filter { name -> rows.count { it.components.containsKey(name) } >= MIN_ROWS / 2 }
            .sorted()
        if (names.size < 2) return EnsembleWeightFit(emptyMap(), rows.size, false)
        val uniform = 1.0 / names.size
        var weights = DoubleArray(names.size) { uniform }

        repeat(ITERATIONS) {
            val gradient = DoubleArray(names.size)
            var usable = 0
            for (row in rows) {
                val actualIndex = when (row.actual) {
                    "3" -> 0
                    "1" -> 1
                    "0" -> 2
                    else -> continue
                }
                val available = names.indices.filter { row.components.containsKey(names[it]) }
                if (available.isEmpty()) continue
                val denominator = available.sumOf { weights[it] }
                if (denominator <= 1e-12) continue
                val numerators = DoubleArray(3) { outcome ->
                    available.sumOf { index ->
                        weights[index] * row.components.getValue(names[index]).component(outcome)
                    }
                }
                val mixture = DoubleArray(3) { outcome -> numerators[outcome] / denominator }
                val actualProbability = mixture[actualIndex].coerceIn(1e-8, 1.0)
                val competitorIndex = (0..2).filter { it != actualIndex }.maxBy { mixture[it] }
                val marginViolation = TOP_PICK_MARGIN + mixture[competitorIndex] - mixture[actualIndex]
                for (index in available) {
                    val probabilities = row.components.getValue(names[index])
                    val actualDerivative = (probabilities.component(actualIndex) * denominator -
                        numerators[actualIndex]) / (denominator * denominator)
                    gradient[index] += -actualDerivative / actualProbability
                    if (marginViolation > 0.0) {
                        val competitorDerivative = (probabilities.component(competitorIndex) * denominator -
                            numerators[competitorIndex]) / (denominator * denominator)
                        gradient[index] += TOP_PICK_WEIGHT * (competitorDerivative - actualDerivative)
                    }
                }
                usable++
            }
            if (usable == 0) return EnsembleWeightFit(emptyMap(), rows.size, false)
            for (i in gradient.indices) {
                gradient[i] = gradient[i] / usable + SHRINKAGE * (weights[i] - uniform)
            }
            weights = projectSimplex(DoubleArray(weights.size) { weights[it] - LEARNING_RATE * gradient[it] })
            if (gradient.maxOf { abs(it) } < 1e-7) return@repeat
        }
        return EnsembleWeightFit(names.indices.associate { names[it] to weights[it] }, rows.size, true)
    }

    private fun Triple<Double, Double, Double>.component(index: Int): Double = when (index) {
        0 -> first
        1 -> second
        else -> third
    }

    /** Euclidean projection onto the probability simplex. */
    private fun projectSimplex(values: DoubleArray): DoubleArray {
        val sorted = values.sortedDescending()
        var cumulative = 0.0
        var rho = 0
        var theta = 0.0
        for (i in sorted.indices) {
            cumulative += sorted[i]
            val candidate = (cumulative - 1.0) / (i + 1)
            if (sorted[i] - candidate > 0.0) {
                rho = i + 1
                theta = candidate
            }
        }
        if (rho == 0) return DoubleArray(values.size) { 1.0 / values.size }
        val result = DoubleArray(values.size) { (values[it] - theta).coerceAtLeast(0.0) }
        val total = result.sum()
        return if (total > 0.0) DoubleArray(result.size) { result[it] / total }
        else DoubleArray(values.size) { 1.0 / values.size }
    }
}
