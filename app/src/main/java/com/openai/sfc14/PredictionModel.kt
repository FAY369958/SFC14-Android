package com.openai.sfc14

/**
 * v0.6 model abstraction.
 *
 * Every model must:
 *  - be fitted ONLY with matches whose kickoff is strictly before the round
 *    being predicted (enforced by [WalkForwardEngine], not by the model itself);
 *  - return a 1X2 probability triple that sums to 1;
 *  - be replaceable / comparable on exactly the same historical rounds.
 *
 * Nothing here knows about Android — all classes are JVM-testable.
 */
data class MatchContext(
    val matchNo: Int,
    val league: String,
    val homeTeam: String,
    val awayTeam: String,
    val kickoffUtc: String,
    val marketHome: Double? = null,
    val marketDraw: Double? = null,
    val marketAway: Double? = null,
    /** Filled by [WalkForwardEngine] so external predictors (e.g. XGBoost dumps) can look up pre-computed forecasts. */
    val externalIssue: String? = null
)

/** A 1X2 probability triple. Codes: 3=主胜, 1=平局, 0=客胜. */
data class ModelPrediction(val pH: Double, val pD: Double, val pA: Double) {

    fun normalised(): ModelPrediction {
        val raw = listOf(pH, pD, pA)
        require(raw.all { it.isFinite() && it >= 0.0 }) { "概率必须为有限非负数" }
        val sum = raw.sum()
        require(sum > 0.0) { "概率总和必须为正" }
        return ModelPrediction(raw[0] / sum, raw[1] / sum, raw[2] / sum)
    }

    fun codeProbability(code: String): Double = when (code) {
        "3" -> pH
        "1" -> pD
        "0" -> pA
        else -> throw IllegalArgumentException("赛果编码必须为3、1或0：$code")
    }

    fun topCode(): String = when {
        pH >= pD && pH >= pA -> "3"
        pD >= pA -> "1"
        else -> "0"
    }

    companion object {
        fun uniform() = ModelPrediction(1.0 / 3.0, 1.0 / 3.0, 1.0 / 3.0)
    }
}

/** One completed match used to train a model. */
data class TrainingMatch(
    val league: String,
    val homeTeam: String,
    val awayTeam: String,
    val kickoffUtc: String,
    val homeGoals: Int? = null,
    val awayGoals: Int? = null,
    val result: String,
    val marketHome: Double? = null,
    val marketDraw: Double? = null,
    val marketAway: Double? = null
)

interface PredictionModel {
    val name: String
    val version: String

    /** Reset internal state and learn from the supplied strictly-past history. */
    fun fit(history: List<TrainingMatch>)

    /** Return null when the model cannot produce a trustworthy prediction. */
    fun predict(context: MatchContext): ModelPrediction?
}
