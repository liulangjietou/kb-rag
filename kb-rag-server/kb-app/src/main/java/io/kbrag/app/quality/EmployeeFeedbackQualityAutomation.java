package io.kbrag.app.quality;

import com.fasterxml.jackson.core.type.TypeReference;
import io.kbrag.common.api.ErrorCode;
import io.kbrag.common.util.JsonUtil;
import io.kbrag.domain.entity.EmployeeConversationRun;
import io.kbrag.domain.enums.FeedbackVerdict;
import io.kbrag.domain.model.AppConfigSnapshot;
import io.kbrag.domain.model.EmployeeCitation;
import io.kbrag.domain.model.EmployeeRunTarget;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Slf4j
@Component
@RequiredArgsConstructor
public class EmployeeFeedbackQualityAutomation {

    private static final String KEY_ROUTED_KB_IDS = "routed_kb_ids";

    private final QualityAutomationConfigService automationConfigService;
    private final EmployeeQualityIssueCreator issueCreator;

    public void onFeedbackSaved(EmployeeConversationRun run) {
        if (run.getFeedbackVerdict() != FeedbackVerdict.BAD
                || !automationConfigService.autoIssueFromEmployeeBadEnabled()) {
            return;
        }
        EmployeeRunTarget target = JsonUtil.parse(run.getTargetJson(), EmployeeRunTarget.class);
        AppConfigSnapshot snapshot = JsonUtil.parse(target.config(), AppConfigSnapshot.class);
        for (String kbId : resolveTargetKbIds(run, snapshot)) {
            try {
                issueCreator.createIfAbsent(run, kbId, target.appVersionId());
            } catch (RuntimeException failure) {
                // 反馈已先行提交，单个知识库建单失败不应影响反馈结果和其他知识库，记录 error 与异常栈后继续
                log.error("auto employee quality issue creation failed, errorCode={}, kbId={}, runId={}",
                        ErrorCode.INTERNAL_ERROR, kbId, run.getRunId(), failure);
            }
        }
    }

    /** 优先收敛到本轮实际引用库，其次本轮路由库，均缺失时兜底应用快照全量库，避免跨库工单噪音。 */
    private List<String> resolveTargetKbIds(EmployeeConversationRun run, AppConfigSnapshot snapshot) {
        List<String> allowed = snapshot.kbIds();
        Set<String> allowedSet = new LinkedHashSet<>(allowed);
        List<String> cited = citedKbIds(run.getReferencesJson(), allowedSet);
        if (CollectionUtils.isNotEmpty(cited)) {
            return cited;
        }
        List<String> routed = routedKbIds(run.getReadSemanticsJson(), allowedSet);
        if (CollectionUtils.isNotEmpty(routed)) {
            return routed;
        }
        return allowed;
    }

    private List<String> citedKbIds(String referencesJson, Set<String> allowed) {
        if (StringUtils.isBlank(referencesJson)) {
            return List.of();
        }
        List<EmployeeCitation> citations = JsonUtil.parse(referencesJson, new TypeReference<>() {});
        if (CollectionUtils.isEmpty(citations)) {
            return List.of();
        }
        Set<String> kbIds = new LinkedHashSet<>();
        for (EmployeeCitation citation : citations) {
            if (citation != null && !citation.inherited() && allowed.contains(citation.kbId())) {
                kbIds.add(citation.kbId());
            }
        }
        return new ArrayList<>(kbIds);
    }

    private List<String> routedKbIds(String readSemanticsJson, Set<String> allowed) {
        if (StringUtils.isBlank(readSemanticsJson)) {
            return List.of();
        }
        Map<String, Object> semantics = JsonUtil.parse(readSemanticsJson, new TypeReference<>() {});
        if (semantics == null || !(semantics.get(KEY_ROUTED_KB_IDS) instanceof List<?> raw)) {
            return List.of();
        }
        Set<String> kbIds = new LinkedHashSet<>();
        for (Object item : raw) {
            if (item instanceof String kbId && allowed.contains(kbId)) {
                kbIds.add(kbId);
            }
        }
        return new ArrayList<>(kbIds);
    }
}