package io.kbrag.api.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.kbrag.api.annotation.AuditedOperation;
import io.kbrag.api.annotation.RequiresPermission;
import io.kbrag.api.dto.ChunkResponse;
import io.kbrag.api.dto.DocumentPreviewResponse;
import io.kbrag.api.dto.DocumentResponse;
import io.kbrag.api.dto.DocumentVisibilityResponse;
import io.kbrag.api.dto.PageResponse;
import io.kbrag.api.dto.ReparseRequest;
import io.kbrag.api.dto.UpdateDocumentVisibilityRequest;
import io.kbrag.app.auth.KbResourceGuard;
import io.kbrag.app.document.DocumentAclService;
import io.kbrag.app.document.DocumentPreviewService;
import io.kbrag.app.document.DocumentService;
import io.kbrag.app.document.DocumentListFilter;
import io.kbrag.app.governance.DocumentGovernanceService;
import io.kbrag.common.api.Result;
import io.kbrag.common.exception.BizException;
import io.kbrag.domain.constant.PermissionCodes;
import io.kbrag.domain.enums.DocVisibility;
import io.kbrag.domain.enums.ProcessStatus;
import io.kbrag.domain.enums.PublishStatus;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Document intake and inspection endpoints.
 *
 * <p>The endpoints keyed by a knowledge base assert its scope directly; the ones keyed by a document id
 * resolve the owning base first through {@link KbResourceGuard}, since otherwise knowing an id would be enough
 * to reach a document of a base the caller was never granted.
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class DocumentController {

    private static final int DEFAULT_PAGE = 1;
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 200;
    private static final String FIELD_VERSION_ID = "version_id";

    private final DocumentService documentService;
    private final DocumentPreviewService documentPreviewService;
    private final DocumentGovernanceService documentGovernanceService;
    private final DocumentAclService documentAclService;
    private final KbResourceGuard kbResourceGuard;

    /**
     * Uploads a document and hands it over to the asynchronous pipeline.
     *
     * @param kbId target knowledge base
     * @param file uploaded file
     * @return document the upload landed on, with the version and the duplicate hints
     */
    @PostMapping("/api/v1/kb/{kbId}/documents")
    @RequiresPermission(PermissionCodes.DOC_WRITE)
    @AuditedOperation(module = "DOCUMENT", action = "UPLOAD", targetType = "DOCUMENT",
            targetId = "#result.data.docId")
    public Result<DocumentResponse> upload(@PathVariable String kbId,
                                           @RequestParam("file") MultipartFile file) {
        kbResourceGuard.requireKb(kbId);
        if (file == null || file.isEmpty()) {
            throw BizException.invalidParam("file is required");
        }
        byte[] content;
        try {
            content = file.getBytes();
        } catch (IOException e) {
            throw BizException.invalidParam("unable to read the uploaded file");
        }
        return Result.success(DocumentResponse.from(
                documentService.upload(kbId, file.getOriginalFilename(), content)));
    }

    /**
     * Lists the documents of a knowledge base.
     *
     * @param kbId          knowledge base business id
     * @param processStatus optional processing state filter
     * @param keyword       文件名的字面关键词
     * @param publishStatus 发布状态筛选
     * @param source        现有接入关联所记录的来源
     * @param updatedFrom   最近更新时间下界，包含边界
     * @param updatedTo     最近更新时间上界，包含边界
     * @param page          one based page number
     * @param size          page size
     * @return paged documents
     */
    @GetMapping("/api/v1/kb/{kbId}/documents")
    @RequiresPermission(PermissionCodes.KB_READ)
    public Result<PageResponse<DocumentResponse>> list(
            @PathVariable String kbId,
            @RequestParam(name = "process_status", required = false) String processStatus,
            @RequestParam(name = "keyword", required = false) String keyword,
            @RequestParam(name = "publish_status", required = false) String publishStatus,
            @RequestParam(name = "source", required = false) String source,
            @RequestParam(name = "updated_from", required = false) String updatedFrom,
            @RequestParam(name = "updated_to", required = false) String updatedTo,
            @RequestParam(name = "config_stale", required = false) Boolean configStale,
            @RequestParam(name = "file_ext", required = false) String fileExt,
            @RequestParam(name = "page", defaultValue = "" + DEFAULT_PAGE) long page,
            @RequestParam(name = "size", defaultValue = "" + DEFAULT_PAGE_SIZE) long size) {
        kbResourceGuard.requireKb(kbId);
        DocumentListFilter filter = new DocumentListFilter(keyword, parseStatus(processStatus),
                parseEnum(publishStatus, PublishStatus.class, "publish_status"),
                parseEnum(source, DocumentListFilter.Source.class, "source"),
                parseTime(updatedFrom, "updated_from"), parseTime(updatedTo, "updated_to"),
                configStale, fileExt);
        return Result.success(PageResponse.from(
                documentService.list(kbId, filter, normalizePage(page), normalizeSize(size)),
                DocumentResponse::from));
    }

    private <E extends Enum<E>> E parseEnum(String value, Class<E> type, String field) {
        if (value == null || value.isBlank()) return null;
        try {
            return Enum.valueOf(type, value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw BizException.invalidParam(field + " 不支持该筛选值");
        }
    }

    private LocalDateTime parseTime(String value, String field) {
        if (value == null || value.isBlank()) return null;
        try {
            return LocalDateTime.parse(value);
        } catch (DateTimeParseException exception) {
            throw BizException.invalidParam(field + " 格式应为 YYYY-MM-DDTHH:mm:ss");
        }
    }

    /**
     * Lists the chunks of the active version of a document.
     *
     * @param docId document business id
     * @param page  one based page number
     * @param size  page size
     * @return paged chunks
     */
    @GetMapping("/api/v1/documents/{docId}/chunks")
    @RequiresPermission(PermissionCodes.KB_READ)
    public Result<PageResponse<ChunkResponse>> chunks(
            @PathVariable String docId,
            @RequestParam(name = "keyword", required = false) String keyword,
            @RequestParam(name = "enabled", required = false) Integer enabled,
            @RequestParam(name = "page", defaultValue = "" + DEFAULT_PAGE) long page,
            @RequestParam(name = "size", defaultValue = "" + DEFAULT_PAGE_SIZE) long size) {
        kbResourceGuard.requireDocumentContentAccess(docId);
        if (enabled != null && enabled != 0 && enabled != 1) {
            throw BizException.invalidParam("enabled 仅支持 0 或 1");
        }
        return Result.success(PageResponse.from(
                documentService.chunks(docId, keyword, enabled, normalizePage(page), normalizeSize(size)),
                ChunkResponse::from));
    }

    /** 签发原文件预签名下载链接，沿用文档内容权限校验。 */
    @GetMapping("/api/v1/documents/{docId}/download-url")
    @RequiresPermission(PermissionCodes.KB_READ)
    public Result<DownloadUrlResponse> downloadUrl(@PathVariable String docId) {
        kbResourceGuard.requireDocumentContentAccess(docId);
        DocumentService.DownloadUrlView view = documentService.downloadUrl(docId);
        return Result.success(new DownloadUrlResponse(view.url(), view.fileName(), view.fileExt(), view.fileSize()));
    }

    /** 更新文档标签并同步当前激活版本分片标签。 */
    @PutMapping("/api/v1/documents/{docId}/tags")
    @RequiresPermission(PermissionCodes.DOC_WRITE)
    @AuditedOperation(module = "DOCUMENT", action = "UPDATE_TAGS", targetType = "DOCUMENT", targetId = "#docId")
    public Result<DocumentResponse> updateTags(@PathVariable String docId,
                                               @RequestBody(required = false) UpdateTagsRequest request) {
        kbResourceGuard.requireDocumentAccess(docId);
        List<String> tags = request == null ? List.of() : request.tagIds();
        return Result.success(DocumentResponse.from(documentService.updateTags(docId, tags)));
    }

    /**
     * Re-runs the pipeline for the latest version of a document.
     *
     * @param docId document business id
     * @return version that was resubmitted
     */
    @PostMapping("/api/v1/documents/{docId}/reindex")
    @RequiresPermission(PermissionCodes.DOC_WRITE)
    @AuditedOperation(module = "DOCUMENT", action = "REINDEX", targetType = "DOCUMENT", targetId = "#docId")
    public Result<Map<String, String>> reindex(@PathVariable String docId) {
        kbResourceGuard.requireDocumentAccess(docId);
        return Result.success(Map.of(FIELD_VERSION_ID, documentService.reindex(docId)));
    }

    /**
     * Returns what a document would be indexed as, while it waits for a confirmation.
     *
     * @param docId document business id
     * @return preview with pre signed image URLs and the textual proxies
     */
    @GetMapping("/api/v1/documents/{docId}/preview")
    @RequiresPermission(PermissionCodes.KB_READ)
    public Result<DocumentPreviewResponse> preview(@PathVariable String docId) {
        kbResourceGuard.requireDocumentContentAccess(docId);
        return Result.success(DocumentPreviewResponse.from(documentPreviewService.preview(docId)));
    }

    /**
     * Confirms a document so the pipeline splits and indexes it.
     *
     * @param docId document business id
     * @return version that was resumed
     */
    @PostMapping("/api/v1/documents/{docId}/confirm")
    @RequiresPermission(PermissionCodes.DOC_WRITE)
    @AuditedOperation(module = "DOCUMENT", action = "CONFIRM", targetType = "DOCUMENT", targetId = "#docId")
    public Result<Map<String, String>> confirm(@PathVariable String docId) {
        kbResourceGuard.requireDocumentAccess(docId);
        return Result.success(Map.of(FIELD_VERSION_ID, documentPreviewService.confirm(docId)));
    }

    /**
     * Re-renders the preview, optionally under an experimental rule set that is not saved.
     *
     * @param docId   document business id
     * @param request optional cleaning rules to try
     * @return refreshed preview, in the same shape the preview endpoint returns
     */
    @PostMapping("/api/v1/documents/{docId}/reparse")
    @RequiresPermission(PermissionCodes.DOC_WRITE)
    @AuditedOperation(module = "DOCUMENT", action = "REPARSE", targetType = "DOCUMENT", targetId = "#docId")
    public Result<DocumentPreviewResponse> reparse(@PathVariable String docId,
                                                  @RequestBody(required = false) ReparseRequest request) {
        kbResourceGuard.requireDocumentContentAccess(docId);
        return Result.success(DocumentPreviewResponse.from(documentPreviewService.reparse(docId,
                request == null ? null : request.cleanRules())));
    }

    /**
     * Moves a document into the recycle bin, out of retrieval but restorable.
     *
     * <p>The URL predates M11 and keeps its meaning of "delete this document" for every caller; what
     * changed is that the deletion is now reversible until the retention period runs out or an
     * explicit purge follows. Chunks, versions and engine copies stay untouched until then.
     *
     * @param docId document business id
     * @return empty success envelope
     */
    @DeleteMapping("/api/v1/documents/{docId}")
    @RequiresPermission(PermissionCodes.DOC_WRITE)
    @AuditedOperation(module = "DOCUMENT", action = "DELETE", targetType = "DOCUMENT", targetId = "#docId")
    public Result<Void> delete(@PathVariable String docId) {
        kbResourceGuard.requireDocumentAccess(docId);
        documentGovernanceService.trash(docId);
        return Result.success(null);
    }

    /**
     * Current visibility of a document together with the granted roles.
     *
     * @param kbId  owning knowledge base business id
     * @param docId document business id
     * @return visibility and granted role ids
     */
    @GetMapping("/api/v1/kb/{kbId}/documents/{docId}/visibility")
    @RequiresPermission(PermissionCodes.DOC_REVIEW)
    public Result<DocumentVisibilityResponse> visibility(@PathVariable String kbId,
                                                         @PathVariable String docId) {
        kbResourceGuard.requireKb(kbId);
        return Result.success(DocumentVisibilityResponse.from(
                documentAclService.visibility(kbId, docId)));
    }

    /**
     * Replaces the visibility of a document and its complete grant set.
     *
     * <p>Guarded by {@code doc:review} like the review verdicts: deciding who may read a document is
     * an editorial clearance decision, not a content edit.
     *
     * @param kbId    owning knowledge base business id
     * @param docId   document business id
     * @param request new visibility and its grants
     * @return empty success envelope
     */
    @PutMapping("/api/v1/kb/{kbId}/documents/{docId}/visibility")
    @RequiresPermission(PermissionCodes.DOC_REVIEW)
    @AuditedOperation(module = "DOCUMENT", action = "UPDATE_VISIBILITY", targetType = "DOCUMENT",
            targetId = "#docId")
    public Result<Void> updateVisibility(@PathVariable String kbId, @PathVariable String docId,
                                         @Valid @RequestBody UpdateDocumentVisibilityRequest request) {
        kbResourceGuard.requireKb(kbId);
        DocVisibility visibility = parseVisibility(request.visibility());
        // Same shape rule as the M15 kb_scope_all pair: a state that ignores its companion list must
        // receive it empty, or the operator meant something the call will not do.
        if (visibility == DocVisibility.INHERIT && CollectionUtils.isNotEmpty(request.roleIds())) {
            throw BizException.invalidParam("visibility 为 INHERIT 时 role_ids 必须为空");
        }
        if (visibility == DocVisibility.RESTRICTED && CollectionUtils.isEmpty(request.roleIds())) {
            throw BizException.invalidParam("visibility 为 RESTRICTED 时 role_ids 不能为空");
        }
        documentAclService.updateVisibility(kbId, docId, visibility, request.roleIds());
        return Result.success(null);
    }

    private DocVisibility parseVisibility(String value) {
        try {
            return DocVisibility.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw BizException.invalidParam("visibility 仅支持 INHERIT 或 RESTRICTED");
        }
    }

    private ProcessStatus parseStatus(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return ProcessStatus.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw BizException.invalidParam("unknown process_status: " + value);
        }
    }

    private long normalizePage(long page) {
        return page < DEFAULT_PAGE ? DEFAULT_PAGE : page;
    }

    private long normalizeSize(long size) {
        if (size < 1) {
            return DEFAULT_PAGE_SIZE;
        }
        return Math.min(size, MAX_PAGE_SIZE);
    }

    public record UpdateTagsRequest(@JsonProperty("tag_ids") List<String> tagIds) { }

    public record DownloadUrlResponse(String url,
                                      @JsonProperty("file_name") String fileName,
                                      @JsonProperty("file_ext") String fileExt,
                                      @JsonProperty("file_size") Long fileSize) { }
}
