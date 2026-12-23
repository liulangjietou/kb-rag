package io.kbrag.api.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.kbrag.api.annotation.AuditedOperation;
import io.kbrag.api.annotation.RequiresPermission;
import io.kbrag.api.dto.CreateEvalDatasetRequest;
import io.kbrag.api.dto.EvalCaseRequest;
import io.kbrag.api.dto.EvalCaseResponse;
import io.kbrag.api.dto.EvalDatasetResponse;
import io.kbrag.api.dto.ImportDemoEvalDatasetResponse;
import io.kbrag.app.auth.KbResourceGuard;
import io.kbrag.app.eval.EvalDatasetService;
import io.kbrag.app.eval.EvalDemoImportService;
import io.kbrag.app.eval.EvalSyntheticCaseService;
import io.kbrag.common.api.Result;
import io.kbrag.domain.constant.PermissionCodes;
import io.kbrag.domain.entity.EvalDataset;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Evaluation data set management endpoints, requirement section 4.5.
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class EvalDatasetController {

    private final EvalDatasetService evalDatasetService;
    private final EvalDemoImportService evalDemoImportService;
    private final EvalSyntheticCaseService evalSyntheticCaseService;
    private final KbResourceGuard kbResourceGuard;

    /**
     * Creates an evaluation data set.
     *
     * @param kbId    owning knowledge base business id
     * @param request name and description
     * @return created data set
     */
    @PostMapping("/api/v1/kb/{kbId}/eval-datasets")
    @RequiresPermission(PermissionCodes.EVAL_WRITE)
    @AuditedOperation(module = "EVAL", action = "CREATE", targetType = "EVAL_DATASET",
            targetId = "#result.data.datasetId")
    public Result<EvalDatasetResponse> create(@PathVariable String kbId,
                                              @Valid @RequestBody CreateEvalDatasetRequest request) {
        kbResourceGuard.requireKb(kbId);
        EvalDataset dataset = evalDatasetService.create(kbId, request.name(), request.description());
        return Result.success(EvalDatasetResponse.from(evalDatasetService.detail(dataset.getDatasetId())));
    }

    /**
     * Lists the data sets of a knowledge base.
     *
     * @param kbId knowledge base business id
     * @return data sets, newest first, each with its latest run summary
     */
    @GetMapping("/api/v1/kb/{kbId}/eval-datasets")
    @RequiresPermission(PermissionCodes.EVAL_READ)
    public Result<List<EvalDatasetResponse>> list(@PathVariable String kbId) {
        kbResourceGuard.requireKb(kbId);
        return Result.success(evalDatasetService.list(kbId).stream().map(EvalDatasetResponse::from).toList());
    }

    /**
     * Imports the bundled demo evaluation case set into a knowledge base, requirement section 5.
     *
     * @param kbId knowledge base the demo documents were imported into
     * @return import outcome, idempotent by data set name
     */
    @PostMapping("/api/v1/kb/{kbId}/eval-datasets/import-demo")
    @RequiresPermission(PermissionCodes.EVAL_WRITE)
    @AuditedOperation(module = "EVAL", action = "IMPORT_DEMO", targetType = "KNOWLEDGE_BASE",
            targetId = "#kbId")
    public Result<ImportDemoEvalDatasetResponse> importDemo(@PathVariable String kbId) {
        kbResourceGuard.requireKb(kbId);
        return Result.success(ImportDemoEvalDatasetResponse.from(evalDemoImportService.importDemo(kbId)));
    }

    /**
     * Loads a data set's detail.
     *
     * @param datasetId data set business id
     * @return detail together with its latest run summary
     */
    @GetMapping("/api/v1/eval-datasets/{datasetId}")
    @RequiresPermission(PermissionCodes.EVAL_READ)
    public Result<EvalDatasetResponse> detail(@PathVariable String datasetId) {
        kbResourceGuard.requireDatasetAccess(datasetId);
        return Result.success(EvalDatasetResponse.from(evalDatasetService.detail(datasetId)));
    }

    /**
     * Deletes a data set together with every case, run and result it owns.
     *
     * @param datasetId data set business id
     * @return empty payload
     */
    @DeleteMapping("/api/v1/eval-datasets/{datasetId}")
    @RequiresPermission(PermissionCodes.EVAL_WRITE)
    @AuditedOperation(module = "EVAL", action = "DELETE", targetType = "EVAL_DATASET", targetId = "#datasetId")
    public Result<Void> delete(@PathVariable String datasetId) {
        kbResourceGuard.requireDatasetAccess(datasetId);
        evalDatasetService.delete(datasetId);
        return Result.success(null);
    }

    /** 导出评测集全部未废弃用例（JSON 列表）。 */
    @GetMapping("/api/v1/eval-datasets/{datasetId}/export")
    @RequiresPermission(PermissionCodes.EVAL_READ)
    public Result<List<EvalCaseResponse>> exportCases(@PathVariable String datasetId) {
        kbResourceGuard.requireDatasetAccess(datasetId);
        return Result.success(evalDatasetService.exportCases(datasetId).stream()
                .map(EvalCaseResponse::from).toList());
    }

    /** 批量导入评测用例（最多 500 条）。 */
    @PostMapping("/api/v1/eval-datasets/{datasetId}/cases/batch-import")
    @RequiresPermission(PermissionCodes.EVAL_WRITE)
    @AuditedOperation(module = "EVAL", action = "BATCH_IMPORT", targetType = "EVAL_DATASET", targetId = "#datasetId")
    public Result<BatchImportResponse> batchImport(@PathVariable String datasetId,
                                                   @Valid @RequestBody BatchImportRequest request) {
        kbResourceGuard.requireDatasetAccess(datasetId);
        List<EvalCaseResponse> imported = evalDatasetService.batchImportCases(datasetId,
                        request.cases().stream().map(EvalCaseRequest::toCommand).toList())
                .stream().map(EvalCaseResponse::from).toList();
        return Result.success(new BatchImportResponse(imported.size(), imported));
    }

    /** 基于知识库现有分片，由对话模型辅助生成候选评测用例草稿（不自动落库）。 */
    @PostMapping("/api/v1/kb/{kbId}/eval-datasets/generate-drafts")
    @RequiresPermission(PermissionCodes.EVAL_WRITE)
    @AuditedOperation(module = "EVAL", action = "GENERATE_DRAFTS", targetType = "KNOWLEDGE_BASE", targetId = "#kbId")
    public Result<List<SyntheticDraftResponse>> generateDrafts(
            @PathVariable String kbId,
            @RequestParam(name = "count", defaultValue = "5") int count) {
        kbResourceGuard.requireKb(kbId);
        return Result.success(evalSyntheticCaseService.generateDrafts(kbId, count).stream()
                .map(draft -> new SyntheticDraftResponse(draft.query(), draft.expectedAnswer(),
                        draft.anchorType(), draft.docId(), draft.chunkId(), draft.span()))
                .toList());
    }

    public record BatchImportRequest(@jakarta.validation.constraints.NotEmpty List<@Valid EvalCaseRequest> cases) { }

    public record BatchImportResponse(@JsonProperty("imported_count") int importedCount,
                                      List<EvalCaseResponse> cases) { }

    public record SyntheticDraftResponse(String query,
                                         @JsonProperty("expected_answer") String expectedAnswer,
                                         @JsonProperty("anchor_type") String anchorType,
                                         @JsonProperty("doc_id") String docId,
                                         @JsonProperty("chunk_id") String chunkId,
                                         String span) { }
}
