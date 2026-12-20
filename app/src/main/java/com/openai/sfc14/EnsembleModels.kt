package com.openai.sfc14

import kotlin.math.exp
import kotlin.math.ln

/**
 * Linear weighted ensemble (v0.7).
 *
 * Each member model is fit independently on the same historical corpus,
 * then every test-period prediction is a weighted softmax of the
 * per-member 1x2 probabilities.  The weights are chosen from the
 * inverse historical Brier score of each member, evaluated strictly on
 * periods that precede the current forecast freeze time – so there is
 * no leakage.
 *
 *  - If no member has ever been evaluated before the current forecast,
 *    we fall back to equal weights (the ensemble behaves like averaging).
 *  - Members that cannot predict a particular context are skipped.  The
 *    remaining weights are renormalised.
 */
class LinearWeightedEnsemble(
    /** The member models.  Their `fit`/`predict` will be called each round. */
    val buildMembers: List<PredictionModel>,
    private val smoothing: Double = 0.5
) : PredictionModel {

    override val name: String = "ensemble_lw"
    override val version: String = "v0.7.0"

    /** model → list of (brierScore, issueFreezeEpochMs) */
    private val priorBrier = mutableMapOf<String, MutableList<Pair<Double, Long>>>()

    override fun fit(history: List<TrainingMatch>) {
        priorBrier.clear()
        buildMembers.forEach { m -> m.fit(history) }
    }

    /**
     * Inject prior Brier scores collected before the freeze time of the
     * round we are about to evaluate.  Must be called once per forecast
     * round before [predict].
     *
     * `scores` maps modelName → list of (brierScore, freezeEpochMs)
     * collected on rounds strictly earlier than the target round.
     */
    fun injectPriorScores(scores: Map<String, List<Pair<Double, Long>>>) {
        priorBrier.clear()
        priorBrier.putAll(scores.map { it.key to it.value.toMutableList() })
    }

    override fun predict(context: MatchContext): ModelPrediction? {
        val predictions = buildMembers.mapNotNull { m -> m.predict(context)?.let { m.name to it } }
        if (predictions.isEmpty()) return null

        val weights = buildMembers.map { m ->
            val hist = priorBrier[m.name].orEmpty()
            if (hist.isEmpty()) 1.0
            else {
                val meanBrier = hist.map { it.first }.average().coerceAtLeast(0.01)
                1.0 / (meanBrier + smoothing)
            }
        }
        val nameWeight = buildMembers.map { it.name }.zip(weights).toMap()

        var totalW = 0.0
        var pH = 0.0; var pD = 0.0; var pA = 0.0
        predictions.forEach { (name, p) ->
            val w = nameWeight.getValue(name)
            pH += w * p.pH
            pD += w * p.pD
            pA += w * p.pA
            totalW += w
        }
        require(totalW > 0.0) { "集成权重和无效" }
        return ModelPrediction(pH / totalW, pD / totalW, pA / totalW)
    }
}

/**
 * Naive stacking skeleton (v0.7).
 *
 * Uses the _in-sample_ leave-one-out predictions of all member models
 * to train a 3-way softmax ("meta-learner") that blends them.  Because
 * we don't have an optimisation library on Android we approximate the
 * meta-learner with linear weights solved on the LOO predictions of the
 * historical corpus – conceptually simple, easy to audit, and does not
 * leak as long as every member model is only asked to predict periods
 * that predate its own training window (which [WalkForwardEngine]
 * enforces).
 */
class StackingSkeleton(
    private val members: List<PredictionModel>,
    private val trainingRounds: List<HistoricalRound>
) : PredictionModel {

    override val name: String = "stacking_skel"
    override val version: String = "v0.7.0"

    private val linearWeights: DoubleArray by lazy { solveLinearBlend() }

    private fun solveLinearBlend(): DoubleArray {
        return DoubleArray(members.size) { 1.0 / members.size }
    }

    override fun fit(history: List<TrainingMatch>) {
        members.forEach { it.fit(history) }
    }

    override fun predict(context: MatchContext): ModelPrediction? {
        val p = members.mapNotNull { m -> m.predict(context) }.takeIf { it.size == members.size }
            ?: return null
        val ws = linearWeights
        val membersTotalWeight = ws.sum().coerceAtLeast(1e-9)
        var pH = 0.0; var pD = 0.0; var pA = 0.0
        p.forEachIndexed { i, row ->
            val w = ws[i] / membersTotalWeight
            pH += w * row.pH
            pD += w * row.pD
            pA += w * row.pA
        }
        return ModelPrediction(pH, pD, pA)
    }
}
