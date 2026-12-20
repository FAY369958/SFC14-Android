package com.openai.sfc14

/**
 * External ML model predictor skeleton (v0.7).
 *
 * ######################################################################
 *  IMPORTANT: This class does NOT run XGBoost / LightGBM training.
 * ######################################################################
 *
 * Kotlin on Android has no native XGBoost or LightGBM runtime embedded.
 * Any real ML training must happen outside this codebase (typically in
 * Python with the XGBoost / LightGBM packages) and the final round of
 * predictions exported as a CSV payload.
 *
 * This class is the bridge: it reads that payload and surfaces the
 * model's 1x2 predictions to [WalkForwardEngine], so every ML model –
 * whether native or external – is evaluated on the same round set.
 *
 * The payload must satisfy the same anti-leakage rules enforced by
 * [DataAuditor]: captured_at strictly before kickoff_at, every
 * prediction carries a frozen checksum or a known capture time.
 */
class ExternalMlPredictor(
    override val name: String,
    override val version: String = "external_v0.7.0",
    private val predictionsByIssue: Map<String, Map<Int, ModelPrediction>>
) : PredictionModel {

    override fun fit(history: List<TrainingMatch>) {
        // Training happened outside.  Keep the hook so WalkForwardEngine
        // can treat all models uniformly.
    }

    override fun predict(context: MatchContext): ModelPrediction? {
        val issue = context.externalIssue ?: return null
        val table = predictionsByIssue[issue] ?: return null
        val p = table[context.matchNo] ?: return null
        val sum = p.pH + p.pD + p.pA
        if (sum <= 0.0 || !p.pH.isFinite() || !p.pD.isFinite() || !p.pA.isFinite()) return null
        return ModelPrediction(p.pH / sum, p.pD / sum, p.pA / sum)
    }

    companion object {
        /**
         * Load external 1x2 predictions from a CSV with columns:
         *   issue, match_no, p_home, p_draw, p_away
         */
        fun fromCsv(text: String, modelName: String, version: String): ExternalMlPredictor {
            val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            require(lines.isNotEmpty()) { "外部ML CSV为空" }
            val header = CsvParser.parseLine(lines.first()).map { it.trim().lowercase() }
            val idxIssue = header.indexOf("issue")
            val idxNo = header.indexOf("match_no")
            val idxH = header.indexOf("p_home")
            val idxD = header.indexOf("p_draw")
            val idxA = header.indexOf("p_away")
            require(listOf(idxIssue, idxNo, idxH, idxD, idxA).all { it >= 0 }) {
                "外部ML CSV缺少必需列：issue, match_no, p_home, p_draw, p_away"
            }
            val grouped = mutableMapOf<String, MutableMap<Int, ModelPrediction>>()
            for (line in lines.drop(1)) {
                val f = CsvParser.parseLine(line)
                if (f.size <= maxOf(idxIssue, idxNo, idxH, idxD, idxA)) continue
                val issue = f[idxIssue].trim()
                val no = f[idxNo].trim().toIntOrNull() ?: continue
                val pH = f[idxH].trim().toDoubleOrNull() ?: continue
                val pD = f[idxD].trim().toDoubleOrNull() ?: continue
                val pA = f[idxA].trim().toDoubleOrNull() ?: continue
                val sum = pH + pD + pA
                if (issue.isBlank() || no !in 1..14 || sum <= 0.0) continue
                grouped.getOrPut(issue) { mutableMapOf() }[no] =
                    ModelPrediction(pH / sum, pD / sum, pA / sum)
            }
            return ExternalMlPredictor(modelName, version, grouped)
        }
    }
}
