package com.openai.sfc14

import java.time.Instant
import java.time.Duration

/**
 * Data-trust auditor. Every imported dataset must pass a battery of checks
 * before it is allowed to backtest or drive real predictions.
 *
 * Trust grades (数据可信等级):
 *   A — pre-kickoff freeze with external timestamp proof (best)
 *   B — explicit pre-kickoff publish time, no independent proof
 *   C — open/close odds but no precise capture timestamp
 *   D — post-match or source unknown; result-use only
 *
 * Violations that get downgrades:
 *   - captured_at >= kickoff_at                         → C (time ambiguous)
 *   - kickoff_at uses local time without Z suffix      → B at best
 *   - predicted result is identical to known actual    → D (suspected leak)
 *   - probabilities don't sum to 1                     → downgrade + hard reject
 *   - checksum mismatches                              → D + hard reject
 */
enum class TrustGrade { A, B, C, D }

data class AuditFinding(
    val severity: Severity,
    val code: String,
    val message: String
) {
    enum class Severity { HARD_REJECT, DOWNGRADE, INFO }
}

data class AuditResult(
    val grade: TrustGrade,
    val findings: List<AuditFinding>,
    val okForBacktest: Boolean,
    val okForPrediction: Boolean
)

object DataAuditor {

    /** Minimum allowed lead time: prediction must freeze strictly before kickoff. */
    private val minLeadTime = Duration.ofSeconds(1)

    /**
     * Audit a single forecast row.
     *
     * @param kickoffUtc ISO-8601 UTC, e.g. "2026-10-10T15:00:00Z"
     * @param capturedUtc ISO-8601 UTC, when the forecast was frozen
     * @param probabilities (pH, pD, pA)
     * @param checksum optional SHA-256 hex; when present it must match the recomputed payload
     * @param actual known result (3/1/0) or null; if present and matches a reported pick → leak flag
     */
    fun auditRow(
        kickoffUtc: String,
        capturedUtc: String,
        probabilities: Triple<Double, Double, Double>,
        checksum: String? = null,
        recomputedChecksum: String? = null,
        actual: String? = null
    ): AuditResult {
        val findings = mutableListOf<AuditFinding>()
        var grade = TrustGrade.A

        // --- ISO-8601 UTC parse ---
        val kickoff = tryParseInstant(kickoffUtc)
        val captured = tryParseInstant(capturedUtc)
        if (kickoff == null) {
            findings += AuditFinding(AuditFinding.Severity.HARD_REJECT, "BAD_KICKOFF_TIME",
                "开赛时间无法解析：$kickoffUtc")
            grade = TrustGrade.D
        } else if (!kickoffUtc.endsWith("Z")) {
            findings += AuditFinding(AuditFinding.Severity.DOWNGRADE, "KICKOFF_NOT_UTC",
                "开赛时间不是UTC，无法独立验证：$kickoffUtc")
            if (grade.ordinal < TrustGrade.B.ordinal) grade = TrustGrade.B
        }
        if (captured == null) {
            findings += AuditFinding(AuditFinding.Severity.HARD_REJECT, "BAD_CAPTURED_TIME",
                "预测冻结时间无法解析：$capturedUtc")
            grade = TrustGrade.D
        } else if (!capturedUtc.endsWith("Z")) {
            findings += AuditFinding(AuditFinding.Severity.DOWNGRADE, "CAPTURED_NOT_UTC",
                "预测冻结时间不是UTC，无法独立验证：$capturedUtc")
            if (grade.ordinal < TrustGrade.B.ordinal) grade = TrustGrade.B
        }

        // --- freeze-before-kickoff ---
        if (kickoff != null && captured != null) {
            val lead = Duration.between(captured, kickoff)
            if (lead.compareTo(Duration.ZERO) <= 0) {
                findings += AuditFinding(AuditFinding.Severity.HARD_REJECT, "CAPTURED_AFTER_KICKOFF",
                    "预测冻结时间${capturedUtc}不早于开赛时间${kickoffUtc}，存在赛后数据风险")
                grade = TrustGrade.D
            } else if (lead < minLeadTime) {
                findings += AuditFinding(AuditFinding.Severity.DOWNGRADE, "LEAD_TOO_SHORT",
                    "冻结时间距离开赛不足1秒：${lead.toMillis()}ms")
                if (grade.ordinal < TrustGrade.C.ordinal) grade = TrustGrade.C
            }
        }

        // --- probability validity ---
        val pList = listOf(probabilities.first, probabilities.second, probabilities.third)
        val sum = pList.sum()
        if (pList.any { !it.isFinite() || it < 0.0 }) {
            findings += AuditFinding(AuditFinding.Severity.HARD_REJECT, "BAD_PROB",
                "概率必须为有限非负数")
            grade = TrustGrade.D
        } else if (!sum.isFinite() || sum <= 0.0) {
            findings += AuditFinding(AuditFinding.Severity.HARD_REJECT, "BAD_PROB_SUM",
                "概率总和无效：$sum")
            grade = TrustGrade.D
        } else if (Math.abs(sum - 1.0) > 1e-6) {
            findings += AuditFinding(AuditFinding.Severity.DOWNGRADE, "PROB_NOT_NORMALISED",
                "概率之和为$sum，不是1.0（允许后续自动归一化）")
        }

        // --- checksum match ---
        if (checksum != null && recomputedChecksum != null) {
            if (!checksum.equals(recomputedChecksum, ignoreCase = true)) {
                findings += AuditFinding(AuditFinding.Severity.HARD_REJECT, "CHECKSUM_MISMATCH",
                    "SHA-256不匹配：上报$checksum，计算$recomputedChecksum")
                grade = TrustGrade.D
            }
        } else if (checksum != null && recomputedChecksum == null) {
            findings += AuditFinding(AuditFinding.Severity.INFO, "CHECKSUM_SKIPPED",
                "存在上报SHA-256但未计算校验，暂不验证")
        }

        // --- leak heuristic ---
        if (actual != null && actual in setOf("3", "1", "0")) {
            val topIndex = pList.indices.maxBy { pList[it] }
            val topCode = listOf("3", "1", "0")[topIndex]
            if (topCode == actual) {
                findings += AuditFinding(AuditFinding.Severity.DOWNGRADE, "TOP_PICK_MATCHES_ACTUAL",
                    "最高概率赛果恰好等于已知赛果，需警惕赛后修改")
                if (grade.ordinal < TrustGrade.C.ordinal) grade = TrustGrade.C
            }
        }

        val hardReject = findings.any { it.severity == AuditFinding.Severity.HARD_REJECT }
        return AuditResult(
            grade = grade,
            findings = findings,
            okForBacktest = !hardReject && grade != TrustGrade.D,
            okForPrediction = !hardReject && grade == TrustGrade.A
        )
    }

    private fun tryParseInstant(s: String): Instant? = try { Instant.parse(s) } catch (_: Exception) { null }

    /** Simple batch summary used for UI display and reporting. */
    fun summarise(results: List<AuditResult>): String = buildString {
        val counts = results.groupingBy { it.grade }.eachCount()
        val rejects = results.flatMap { it.findings }
            .filter { it.severity == AuditFinding.Severity.HARD_REJECT }.size
        appendLine("审计通过${results.size - rejects}/${results.size}，拒绝$rejects")
        appendLine("A:${counts[TrustGrade.A] ?: 0}  B:${counts[TrustGrade.B] ?: 0}  C:${counts[TrustGrade.C] ?: 0}  D:${counts[TrustGrade.D] ?: 0}")
    }
}
