package io.kbrag.domain.service;

import io.kbrag.domain.model.FinalAnswerCaseOutcome;
import io.kbrag.domain.model.FinalAnswerMetrics;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Covers final-answer metric aggregation and its failure accounting.
 *
 * @author owlzhangfq@gmail.com
 */
class FinalAnswerMetricsCalculatorTest {

    private final FinalAnswerMetricsCalculator calculator = new FinalAnswerMetricsCalculator();

    @Test
    void shouldExcludeJudgeFailuresFromMeansAndCountThemSeparately() {
        FinalAnswerCaseOutcome judged = outcome("c1", 5, 4, 100);
        FinalAnswerCaseOutcome failed = new FinalAnswerCaseOutcome("c2", null, null, null,
                null, null, null, null, 300, true, false, false);

        FinalAnswerMetrics metrics = calculator.aggregate(List.of(judged, failed));

        assertEquals(5.0d, metrics.score());
        assertEquals(4.0d, metrics.faithfulness());
        assertEquals(1, metrics.evaluatedCases());
        assertEquals(1, metrics.judgeFailedCases());
        assertEquals(100, metrics.latencyP95Ms());
    }

    @Test
    void shouldCalculateP95WithNearestRank() {
        FinalAnswerMetrics metrics = calculator.aggregate(List.of(
                outcome("c1", 5, 5, 10), outcome("c2", 4, 4, 20),
                outcome("c3", 3, 3, 30), outcome("c4", 2, 2, 40)));

        assertEquals(40, metrics.latencyP95Ms());
        assertEquals(3.5d, metrics.score());
    }

    @Test
    void shouldReportCorrectRefusalsAndFalseRefusalsSeparately() {
        FinalAnswerMetrics metrics = calculator.aggregate(List.of(
                decision("r1", true, true), decision("r2", true, false),
                decision("a1", false, true), decision("a2", false, true),
                decision("a3", false, true), decision("a4", false, false)));

        assertEquals(0.5d, metrics.correctRefusalRate());
        assertEquals(0.25d, metrics.falseRefusalRate());
        assertEquals(2, metrics.refusalCases());
        assertEquals(4.0d / 6, metrics.refusalAccuracy());
    }

    @Test
    void shouldLeaveARateEmptyWhenTheRunHasNoSuchCase() {
        FinalAnswerMetrics metrics = calculator.aggregate(List.of(decision("a1", false, true)));

        // 没有拒答题时报 0% 会被读成「该拒答的全都没拒」。
        assertNull(metrics.correctRefusalRate());
        assertEquals(0.0d, metrics.falseRefusalRate());
    }

    private FinalAnswerCaseOutcome decision(String caseId, boolean expectedRefusal, boolean correct) {
        return new FinalAnswerCaseOutcome(caseId, 5, 5, 5, 5, 5, 5, correct, 10, true, false, expectedRefusal);
    }

    private FinalAnswerCaseOutcome outcome(String caseId, int score, int faithfulness, int latency) {
        return new FinalAnswerCaseOutcome(caseId, score, score, faithfulness, score, score, score,
                true, latency, true, false, false);
    }
}
