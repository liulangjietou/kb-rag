package io.kbrag.domain.model;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Aggregated final-answer quality metrics of one evaluation run.
 *
 * @param score                mean overall answer score
 * @param correctness          mean correctness score
 * @param faithfulness         mean faithfulness score
 * @param completeness         mean completeness score
 * @param citationCorrectness  mean citation correctness score
 * @param citationCompleteness mean citation completeness score
 * @param refusalAccuracy      correct refuse/answer decisions divided by judged cases
 * @param evaluatedCases       cases with a valid final-answer judgment
 * @param judgeFailedCases     answer cases whose judge call did not yield a valid judgment
 * @param latencyP95Ms         generation latency 95th percentile in milliseconds
 * @param correctRefusalRate   应拒答的题中正确拒答的比例，没有这类题时为 {@code null}
 * @param falseRefusalRate     可回答的题中被误拒的比例，没有这类题时为 {@code null}
 * @param refusalCases         参与统计的应拒答题数
 *
 * @author owlzhangfq@gmail.com
 */
public record FinalAnswerMetrics(
        double score,
        double correctness,
        double faithfulness,
        double completeness,
        @JsonProperty("citation_correctness") double citationCorrectness,
        @JsonProperty("citation_completeness") double citationCompleteness,
        @JsonProperty("refusal_accuracy") double refusalAccuracy,
        @JsonProperty("evaluated_cases") int evaluatedCases,
        @JsonProperty("judge_failed_cases") int judgeFailedCases,
        @JsonProperty("latency_p95_ms") int latencyP95Ms,
        @JsonProperty("correct_refusal_rate") Double correctRefusalRate,
        @JsonProperty("false_refusal_rate") Double falseRefusalRate,
        @JsonProperty("refusal_cases") int refusalCases) {
}
