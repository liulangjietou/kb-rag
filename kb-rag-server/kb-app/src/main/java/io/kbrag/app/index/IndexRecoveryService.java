package io.kbrag.app.index;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import io.kbrag.app.kb.KnowledgeBaseService;
import io.kbrag.common.api.ErrorCode;
import io.kbrag.domain.config.KbProperties;
import io.kbrag.domain.context.ModelUsageContextHolder;
import io.kbrag.domain.entity.Document;
import io.kbrag.domain.entity.DocumentVersion;
import io.kbrag.domain.entity.KbTask;
import io.kbrag.domain.entity.KnowledgeBase;
import io.kbrag.domain.enums.DocumentVersionStatus;
import io.kbrag.domain.enums.ProcessStatus;
import io.kbrag.domain.enums.TaskStatus;
import io.kbrag.domain.enums.TaskType;
import io.kbrag.domain.mapper.DocumentMapper;
import io.kbrag.domain.mapper.DocumentVersionMapper;
import io.kbrag.domain.mapper.KbTaskMapper;
import io.kbrag.domain.model.ModelUsageContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/**
 * 续跑因进程退出而中断的索引任务。
 *
 * <p>索引任务在内存里排队，进程一退出，排队中和处理到一半的文档就再也没有人推进，控制台上永远显示
 * 「处理中」。这里定期找出这类文档重新提交。索引流程先写后删、可以安全重跑，所以选择续跑，而不是像评测
 * 那样只标记失败。
 *
 * <p>这不是任务队列：没有租约，也不支持多实例竞争领取，边界见部署文档 DURABLE-SCHEDULING-DECISION。
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IndexRecoveryService {

    private static final int NOT_TRASHED = 0;
    private static final int PAGE_SIZE = 200;
    private static final String INTERRUPTED_REASON = "处理中断：执行进程已退出";
    private static final String ABANDONED_REASON = "处理多次中断，已停止自动续跑，请检查该文档后手动重新索引";

    /** 只由执行线程推进的状态；PENDING_CONFIRM 等的是人，不在其中。 */
    private static final Collection<ProcessStatus> PROCESSING = List.of(
            ProcessStatus.UPLOADED, ProcessStatus.PARSING, ProcessStatus.PARSED, ProcessStatus.INDEXING);

    /** 图谱抽取不在其中：它按小时计，进度也不经过本进程的登记，无法可靠判断是否中断。 */
    private static final Collection<TaskType> RECOVERABLE = List.of(
            TaskType.PARSE, TaskType.INDEX, TaskType.REBUILD, TaskType.CLEANUP);

    private final DocumentMapper documentMapper;
    private final DocumentVersionMapper documentVersionMapper;
    private final KbTaskMapper kbTaskMapper;
    private final KnowledgeBaseService knowledgeBaseService;
    private final IndexPipelineService indexPipelineService;
    private final IndexTaskDispatcher taskDispatcher;
    private final KbProperties properties;

    /** 定时入口。 */
    @Scheduled(fixedDelayString = "${kb.index.recovery-interval-ms:60000}")
    public void scan() {
        if (!properties.getIndex().isRecoveryEnabled()) {
            return;
        }
        try {
            int resumed = recover();
            if (resumed > 0) {
                log.info("interrupted index tasks resumed, documents={}", resumed);
            }
        } catch (Exception e) {
            log.error("index recovery scan failed, errorCode={}", ErrorCode.INTERNAL_ERROR, e);
        }
    }

    /**
     * 执行一轮续跑。
     *
     * @return 重新提交的文档数
     */
    public int recover() {
        LocalDateTime staleBefore = LocalDateTime.now()
                .minusMinutes(properties.getIndex().getRecoveryTimeoutMinutes());
        int resumed = closeInterruptedTasks(staleBefore);
        resumed += resumeDocuments(staleBefore);
        return resumed + resumeQueuedVersions(staleBefore);
    }

    /**
     * 关闭没有线程在推进的任务行，并续跑其中尚未开始的版本回滚。
     *
     * <p>回滚在开始之前不会改动文档状态，任务行是它唯一的痕迹，所以要从这里续跑；其余类型由文档状态续跑。
     * 索引清理置为失败后，由它自己的重试扫描接手。
     */
    private int closeInterruptedTasks(LocalDateTime staleBefore) {
        int resumed = 0;
        List<KbTask> tasks = kbTaskMapper.selectList(new LambdaQueryWrapper<KbTask>()
                .in(KbTask::getTaskType, RECOVERABLE)
                .in(KbTask::getStatus, TaskStatus.PENDING, TaskStatus.RUNNING)
                .lt(KbTask::getUpdatedAt, staleBefore)
                .orderByAsc(KbTask::getId));
        for (KbTask task : tasks) {
            // 待执行的清理任务已有自己的重试扫描。
            boolean pendingCleanup = task.getTaskType() == TaskType.CLEANUP
                    && task.getStatus() == TaskStatus.PENDING;
            if (pendingCleanup || taskDispatcher.isInFlight(task.getBizId()) || !closeInterrupted(task)) {
                continue;
            }
            if (task.getTaskType() == TaskType.REBUILD && task.getStatus() == TaskStatus.PENDING
                    && resumeRestore(task.getBizId())) {
                resumed++;
            }
        }
        return resumed;
    }

    /** 条件更新：任务在查询之后已经结束的话，保持它真实的结果。 */
    private boolean closeInterrupted(KbTask task) {
        int interruptions = interruptionsOf(task) + (task.getStatus() == TaskStatus.RUNNING ? 1 : 0);
        return kbTaskMapper.update(null, new LambdaUpdateWrapper<KbTask>()
                .set(KbTask::getStatus, TaskStatus.FAILED)
                .set(KbTask::getFailReason, INTERRUPTED_REASON)
                .set(KbTask::getInterruptedCount, interruptions)
                .eq(KbTask::getTaskId, task.getTaskId())
                .eq(KbTask::getStatus, task.getStatus())) > 0;
    }

    private boolean resumeRestore(String versionId) {
        DocumentVersion version = documentVersionMapper.selectOne(new LambdaQueryWrapper<DocumentVersion>()
                .eq(DocumentVersion::getVersionId, versionId)
                .last("limit 1"));
        Document document = version == null ? null : documentMapper.selectOne(new LambdaQueryWrapper<Document>()
                .eq(Document::getDocId, version.getDocId())
                .eq(Document::getTrashed, NOT_TRASHED)
                .last("limit 1"));
        return document != null
                && submitAttributed(document, versionId, () -> indexPipelineService.submitRestore(versionId));
    }

    private int resumeDocuments(LocalDateTime staleBefore) {
        int resumed = 0;
        long cursor = 0;
        while (resumed < properties.getIndex().getRecoveryBatchSize()) {
            // 按 id 翻页而不是只取第一批：大批量重建时，最前面可能全是本进程正在排队的文档。
            List<Document> page = documentMapper.selectList(new LambdaQueryWrapper<Document>()
                    .in(Document::getProcessStatus, PROCESSING)
                    .eq(Document::getTrashed, NOT_TRASHED)
                    .lt(Document::getUpdatedAt, staleBefore)
                    .gt(Document::getId, cursor)
                    .orderByAsc(Document::getId)
                    .last("limit " + PAGE_SIZE));
            if (CollectionUtils.isEmpty(page)) {
                return resumed;
            }
            for (Document document : page) {
                if (resumed < properties.getIndex().getRecoveryBatchSize() && resume(document)) {
                    resumed++;
                }
            }
            cursor = page.get(page.size() - 1).getId();
        }
        return resumed;
    }

    /**
     * 续跑排队时就丢失的新版本。
     *
     * <p>给已有文档上传新版本时，文档在线程开工之前仍显示旧版本的状态，按文档状态扫不到它，任务行也还没有
     * 创建，版本自己的「构建中」是唯一的痕迹。
     */
    private int resumeQueuedVersions(LocalDateTime staleBefore) {
        int resumed = 0;
        long cursor = 0;
        while (resumed < properties.getIndex().getRecoveryBatchSize()) {
            List<DocumentVersion> page = documentVersionMapper.selectList(new LambdaQueryWrapper<DocumentVersion>()
                    .eq(DocumentVersion::getStatus, DocumentVersionStatus.BUILDING)
                    .lt(DocumentVersion::getUpdatedAt, staleBefore)
                    .gt(DocumentVersion::getId, cursor)
                    .orderByAsc(DocumentVersion::getId)
                    .last("limit " + PAGE_SIZE));
            if (CollectionUtils.isEmpty(page)) {
                return resumed;
            }
            for (DocumentVersion version : page) {
                if (resumed < properties.getIndex().getRecoveryBatchSize() && resumeQueued(version)) {
                    resumed++;
                }
            }
            cursor = page.get(page.size() - 1).getId();
        }
        return resumed;
    }

    private boolean resumeQueued(DocumentVersion version) {
        if (taskDispatcher.isInFlight(version.getVersionId())) {
            return false;
        }
        Document document = documentMapper.selectOne(new LambdaQueryWrapper<Document>()
                .eq(Document::getDocId, version.getDocId())
                .eq(Document::getTrashed, NOT_TRASHED)
                .last("limit 1"));
        // 处理中的文档由上一步负责；等待确认的停在人手里，不是中断。
        if (document == null || PROCESSING.contains(document.getProcessStatus())
                || document.getProcessStatus() == ProcessStatus.PENDING_CONFIRM) {
            return false;
        }
        boolean superseded = documentVersionMapper.selectCount(new LambdaQueryWrapper<DocumentVersion>()
                .eq(DocumentVersion::getDocId, version.getDocId())
                .gt(DocumentVersion::getId, version.getId())) > 0;
        if (superseded) {
            // 续跑成功就会激活，旧内容会顶掉更新的版本。
            failVersion(version.getVersionId());
            log.info("interrupted version closed because a newer one exists, docId={}, versionId={}",
                    version.getDocId(), version.getVersionId());
            return false;
        }
        return submitAttributed(document, version.getVersionId(),
                () -> indexPipelineService.submit(version.getVersionId()));
    }

    private void failVersion(String versionId) {
        documentVersionMapper.update(null, new LambdaUpdateWrapper<DocumentVersion>()
                .set(DocumentVersion::getStatus, DocumentVersionStatus.BUILD_FAILED)
                .eq(DocumentVersion::getVersionId, versionId)
                .eq(DocumentVersion::getStatus, DocumentVersionStatus.BUILDING));
    }

    private boolean resume(Document document) {
        DocumentVersion building = documentVersionMapper.selectOne(new LambdaQueryWrapper<DocumentVersion>()
                .eq(DocumentVersion::getDocId, document.getDocId())
                .eq(DocumentVersion::getStatus, DocumentVersionStatus.BUILDING)
                .orderByDesc(DocumentVersion::getId)
                .last("limit 1"));
        String versionId = building == null ? document.getCurrentVersionId() : building.getVersionId();
        if (versionId == null || taskDispatcher.isInFlight(versionId)) {
            return false;
        }
        if (interruptionsOf(latestTask(versionId)) >= properties.getIndex().getMaxInterruptions()) {
            abandon(document, building, versionId);
            return false;
        }
        // 没有构建中的版本，说明中断的是对当前版本的重建，应按重建续跑以复用解析产物。
        return submitAttributed(document, versionId, building == null
                ? () -> indexPipelineService.submitRebuild(versionId)
                : () -> indexPipelineService.submit(versionId));
    }

    private KbTask latestTask(String versionId) {
        return kbTaskMapper.selectOne(new LambdaQueryWrapper<KbTask>()
                .eq(KbTask::getBizId, versionId)
                .in(KbTask::getTaskType, TaskType.INDEX, TaskType.REBUILD)
                .orderByDesc(KbTask::getInterruptedCount)
                .last("limit 1"));
    }

    private int interruptionsOf(KbTask task) {
        return task == null || task.getInterruptedCount() == null ? 0 : task.getInterruptedCount();
    }

    private void abandon(Document document, DocumentVersion building, String versionId) {
        documentMapper.update(null, new LambdaUpdateWrapper<Document>()
                .set(Document::getProcessStatus, ProcessStatus.INDEX_FAILED)
                .set(Document::getFailReason, ABANDONED_REASON)
                .eq(Document::getDocId, document.getDocId())
                .in(Document::getProcessStatus, PROCESSING));
        if (building != null) {
            failVersion(building.getVersionId());
        }
        // 之后由人工重新索引，属于一次全新的尝试，不应背着旧的中断次数。
        kbTaskMapper.update(null, new LambdaUpdateWrapper<KbTask>()
                .set(KbTask::getInterruptedCount, 0)
                .eq(KbTask::getBizId, versionId));
        log.error("index recovery gave up on a document, errorCode={}, docId={}",
                ErrorCode.INTERNAL_ERROR, document.getDocId());
    }

    /** 续跑产生的模型调用仍要计入文档所属租户。 */
    private boolean submitAttributed(Document document, String versionId, Runnable submission) {
        KnowledgeBase base = knowledgeBaseService.find(document.getKbId());
        if (base == null) {
            log.info("skip recovery of a document whose knowledge base is gone, docId={}", document.getDocId());
            return false;
        }
        ModelUsageContextHolder.run(new ModelUsageContext(base.getTenantId(),
                ModelUsageContext.SOURCE_SCHEDULED, versionId), submission);
        log.info("interrupted index task resubmitted, docId={}, versionId={}", document.getDocId(), versionId);
        return true;
    }
}
