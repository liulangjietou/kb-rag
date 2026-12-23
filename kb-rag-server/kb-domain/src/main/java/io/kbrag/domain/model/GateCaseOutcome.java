package io.kbrag.domain.model;

/**
 * One case's result as the release gate reads it back from a finished evaluation run.
 *
 * <p>Flat and free of persistence types so the intersection recomputation stays a pure function: the gate
 * has to recompute its metrics on the cases <b>both</b> runs actually judged, and doing that arithmetic
 * over plain values is what makes it testable with hand picked numbers instead of two mocked runs.
 *
 * @param caseId             case business id, the key the intersection is taken on
 * @param hit                {@code true} when the case was answered within the top {@code K}
 * @param evidenceHitCount   evidences covered within the top {@code K}
 * @param evidenceTotalCount evidences the case declares
 * @param degraded           {@code true} when the case still carried a degradation marker after retries
 *
 * @author owlzhangfq@gmail.com
 */
public record GateCaseOutcome(
        String caseId,
        boolean hit,
        int evidenceHitCount,
        int evidenceTotalCount,
        boolean degraded) {

    /**
     * Per case {@code Recall@K} contribution.
     *
     * @return covered over declared, {@code 0} when the case declares no evidence
     */
    public double recallFraction() {
        return evidenceTotalCount == 0 ? 0.0d : (double) evidenceHitCount / evidenceTotalCount;
    }

    /**
     * 是否参与检索指标。
     *
     * <p>没有标准证据的题用来考察拒答，无论召回什么都不可能命中，计入检索指标只会按拒答题的占比压低分数。
     *
     * @return {@code true} 表示该题声明了至少一条证据
     */
    public boolean hasEvidence() {
        return evidenceTotalCount > 0;
    }
}
