package io.kbrag.app.index;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import io.kbrag.common.api.ErrorCode;
import io.kbrag.common.constant.KbConstants;
import io.kbrag.domain.entity.IndexRegistry;
import io.kbrag.domain.entity.KnowledgeBase;
import io.kbrag.domain.enums.IndexRegistryStatus;
import io.kbrag.domain.enums.VectorEngine;
import io.kbrag.domain.mapper.IndexRegistryMapper;
import io.kbrag.domain.mapper.KnowledgeBaseMapper;
import io.kbrag.domain.model.AppIndexSnapshot;
import io.kbrag.domain.port.FulltextStore;
import io.kbrag.domain.port.VectorStore;
import io.kbrag.domain.service.IndexNaming;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Creates, retires and broadcasts to the immutable index snapshots of a release, requirement section 4.7
 * "index snapshot".
 *
 * <p><b>What a snapshot is.</b> One new physical index per engine of a knowledge base, holding the corpus as
 * it stood at release time, registered in {@code t_kb_index_registry} and deliberately <em>not</em> bound to
 * any alias. The live index and its alias are untouched, which is what lets the knowledge base go on being
 * indexed while a released application version keeps answering out of the corpus its release gate measured.
 *
 * <p><b>Why the sequence is knowledge base level.</b> A full mode deployment snapshots two indices per base -
 * the BM25 index and the vector collection - and they belong to the same release. Deriving one {@code sN} per
 * base and using it for both makes that grouping readable from the index names alone, which is what an
 * operator needs when a backup has to be matched to a version by hand.
 *
 * <p><b>Why the sequence comes from the registry.</b> The registry is the only record that survives a process
 * restart and knows about snapshots an application version no longer references. Deriving the next sequence
 * from the application versions instead would reuse a number whose index still exists, and the reuse would be
 * discovered as a name collision at the worst possible moment.
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IndexSnapshotService {

    /** A snapshot is never the target of an alias, so its registry row is not the current one. */
    private static final int NOT_CURRENT = 0;

    /** Sequence of the first snapshot of a knowledge base. */
    private static final int FIRST_SEQUENCE = 1;

    /** 远长于单次复制的超时上限，超过它仍在构建只可能是进程已经退出。 */
    private static final Duration BUILD_ABANDONED_AFTER = Duration.ofHours(6);

    private final IndexAliasManager indexAliasManager;
    private final IndexNaming indexNaming;
    private final FulltextStore fulltextStore;
    private final VectorStore vectorStore;
    private final IndexRegistryMapper indexRegistryMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;

    /**
     * Snapshots every engine of one knowledge base.
     *
     * <p>先登记再复制：登记行是物理索引唯一的线索，反过来做的话，复制之后、登记之前失败的索引谁也找不到。
     * 任一引擎失败时，本次已经登记的全部在这里撤回，因为调用方只拿得到成功返回的名字；它只需撤回此前
     * 其他知识库的快照。
     *
     * <p>登记本身也是对名字的占用。两个应用同时发布同一个知识库会算出相同序号，后登记的那个撞唯一键失败，
     * 此时名字不属于它，不能去删。
     *
     * @param kbId knowledge base business id
     * @return one snapshot descriptor per engine, in write order
     */
    public List<AppIndexSnapshot> snapshot(String kbId) {
        int sequence = nextSequence(kbId);
        String tenantId = tenantOf(kbId);
        List<IndexTarget> targets = indexAliasManager.resolveTargets(kbId);
        List<AppIndexSnapshot> created = new ArrayList<>(targets.size());
        for (IndexTarget target : targets) {
            String snapshotName = indexNaming.snapshotPhysicalName(tenantId, kbId,
                    target.embeddingSegment(), sequence);
            try {
                register(kbId, target, snapshotName, indexNaming.snapshotSegment(sequence));
                created.add(new AppIndexSnapshot(kbId, target.engine().code(), snapshotName));
                if (target.engine() == VectorEngine.ES) {
                    fulltextStore.snapshotIndex(target.physicalIndexName(), snapshotName);
                } else {
                    vectorStore.snapshotIndex(target.physicalIndexName(), snapshotName);
                }
                markStatus(snapshotName, IndexRegistryStatus.ACTIVE);
            } catch (RuntimeException e) {
                drop(created);
                throw e;
            }
        }
        log.info("index snapshot created, kbId={}, sequence={}, indexes={}",
                kbId, sequence, created.stream().map(AppIndexSnapshot::physicalIndexName).toList());
        return created;
    }

    /**
     * Marks the registry rows of snapshot indices for cleanup and deletes the indices.
     *
     * <p>Best effort per snapshot: a name that cannot be deleted is logged and the remaining ones are still
     * attempted. The two callers are a release rolling its own half built snapshots back and the retention
     * pass retiring expired ones, and for both the worst outcome of a failure is an index that costs disk -
     * far cheaper than abandoning the rest of the cleanup.
     *
     * <p>先标记再删除：引擎此刻不可用时，待清理标记留给 {@link #retryUnfinishedCleanup()}。
     *
     * @param snapshots snapshots to drop, ignored when empty
     */
    public void drop(List<AppIndexSnapshot> snapshots) {
        if (CollectionUtils.isEmpty(snapshots)) {
            return;
        }
        for (AppIndexSnapshot snapshot : snapshots) {
            try {
                markStatus(snapshot.physicalIndexName(), IndexRegistryStatus.PENDING_CLEANUP);
                dropPhysical(snapshot.engine(), snapshot.physicalIndexName());
            } catch (Exception e) {
                log.error("snapshot index could not be dropped, errorCode={}, index={}",
                        ErrorCode.INTERNAL_ERROR, snapshot.physicalIndexName(), e);
            }
        }
        log.info("snapshot indexes retired, count={}, indexes={}", snapshots.size(),
                snapshots.stream().map(AppIndexSnapshot::physicalIndexName).toList());
    }

    /**
     * 再次删除此前没删掉的快照，以及进程中途退出留下的半成品。
     *
     * <p>登记行删完也保留：序号由它推算，删掉会让新快照用上旧名字。因此每次都会重新看到已经清理过的行，
     * 先探测再删除，物理索引已不存在的直接略过。
     *
     * @return 本次实际删除的物理索引数
     */
    public int retryUnfinishedCleanup() {
        LocalDateTime abandonedBefore = LocalDateTime.now().minus(BUILD_ABANDONED_AFTER);
        List<IndexRegistry> rows = indexRegistryMapper.selectList(new LambdaQueryWrapper<IndexRegistry>()
                .likeRight(IndexRegistry::getSnapshotVersion, KbConstants.SNAPSHOT_SEGMENT_PREFIX)
                .and(unfinished -> unfinished
                        .eq(IndexRegistry::getStatus, IndexRegistryStatus.PENDING_CLEANUP)
                        .or(building -> building
                                .eq(IndexRegistry::getStatus, IndexRegistryStatus.BUILDING)
                                .lt(IndexRegistry::getUpdatedAt, abandonedBefore))));
        int dropped = 0;
        for (IndexRegistry row : rows) {
            try {
                if (row.getStatus() == IndexRegistryStatus.BUILDING) {
                    markStatus(row.getPhysicalIndexName(), IndexRegistryStatus.PENDING_CLEANUP);
                }
                if (physicalExists(row.getEngine(), row.getPhysicalIndexName())) {
                    dropPhysical(row.getEngine(), row.getPhysicalIndexName());
                    dropped++;
                }
            } catch (Exception e) {
                log.error("leftover snapshot index could not be dropped, errorCode={}, index={}",
                        ErrorCode.INTERNAL_ERROR, row.getPhysicalIndexName(), e);
            }
        }
        return dropped;
    }

    private boolean physicalExists(String engine, String physicalIndexName) {
        return VectorEngine.from(engine) == VectorEngine.ES
                ? fulltextStore.indexExists(physicalIndexName) : vectorStore.indexExists(physicalIndexName);
    }

    private void dropPhysical(String engine, String physicalIndexName) {
        if (VectorEngine.from(engine) == VectorEngine.ES) {
            fulltextStore.dropIndex(physicalIndexName);
        } else {
            vectorStore.dropIndex(physicalIndexName);
        }
    }

    private void markStatus(String physicalIndexName, IndexRegistryStatus status) {
        indexRegistryMapper.update(null, new LambdaUpdateWrapper<IndexRegistry>()
                .set(IndexRegistry::getStatus, status)
                .eq(IndexRegistry::getPhysicalIndexName, physicalIndexName));
    }

    /**
     * Mirrors the retrieval switch of chunks into every live snapshot of a knowledge base, requirement
     * section 4.5 "disable a chunk".
     *
     * <p><b>Why disabling crosses into snapshots at all, when nothing else does.</b> Disabling a chunk is a
     * quality stop: an operator found content that must stop being served, and "served" includes every
     * released version still answering out of a snapshot. Content edits are the opposite case - a snapshot is
     * meant to hold the text of its release, so re-embedding a corrected chunk into it would rewrite history.
     *
     * <p>Best effort: a snapshot whose engine refuses the update is logged and the remaining ones still get
     * it. The live index has already been updated by the caller, and MySQL - which every retrieval reads the
     * text from - already says disabled, so a stale flag in a snapshot can only waste a recall slot.
     *
     * @param kbId     knowledge base business id
     * @param chunkIds chunk ids to update, ignored when empty
     * @param enabled  new retrieval switch value
     */
    public void broadcastEnabled(String kbId, List<String> chunkIds, boolean enabled) {
        if (CollectionUtils.isEmpty(chunkIds)) {
            return;
        }
        List<IndexRegistry> snapshots = activeSnapshotsOf(kbId);
        if (CollectionUtils.isEmpty(snapshots)) {
            return;
        }
        for (IndexRegistry snapshot : snapshots) {
            try {
                boolean esEngine = VectorEngine.from(snapshot.getEngine()) == VectorEngine.ES;
                // A bulk update against a name that no longer exists would make Elasticsearch auto create
                // an empty index under the snapshot's name. That empty index then satisfies the existence
                // probe of the retrieval context resolver, so the snapshot_index_missing degradation would
                // silently stop firing and released calls would read an empty snapshot as a valid one. The
                // broadcast therefore refuses to touch a name whose index is gone instead of recreating it.
                boolean exists = esEngine
                        ? fulltextStore.indexExists(snapshot.getPhysicalIndexName())
                        : vectorStore.indexExists(snapshot.getPhysicalIndexName());
                if (!exists) {
                    log.error("enabled flag broadcast skipped, snapshot index missing, errorCode={}, index={}",
                            ErrorCode.INTERNAL_ERROR, snapshot.getPhysicalIndexName());
                    continue;
                }
                if (esEngine) {
                    fulltextStore.updateEnabled(snapshot.getPhysicalIndexName(), chunkIds, enabled);
                } else {
                    vectorStore.updateEnabled(snapshot.getPhysicalIndexName(), chunkIds, enabled);
                }
            } catch (Exception e) {
                log.error("enabled flag broadcast to a snapshot failed, errorCode={}, index={}",
                        ErrorCode.INTERNAL_ERROR, snapshot.getPhysicalIndexName(), e);
            }
        }
        log.info("enabled flag broadcast to snapshots, kbId={}, snapshots={}, chunks={}, enabled={}",
                kbId, snapshots.size(), chunkIds.size(), enabled);
    }

    /**
     * Registry rows of the snapshots of a knowledge base that are still live.
     *
     * <p>Told apart from a live index by the snapshot segment: the live one is {@code v1} and a snapshot is
     * {@code sN}, so the prefix match is an exact predicate rather than a guess about the alias state.
     *
     * @param kbId knowledge base business id
     * @return registry rows, empty when the base has no snapshot
     */
    public List<IndexRegistry> activeSnapshotsOf(String kbId) {
        return indexRegistryMapper.selectList(new LambdaQueryWrapper<IndexRegistry>()
                .eq(IndexRegistry::getKbId, kbId)
                .eq(IndexRegistry::getStatus, IndexRegistryStatus.ACTIVE)
                .likeRight(IndexRegistry::getSnapshotVersion, KbConstants.SNAPSHOT_SEGMENT_PREFIX));
    }

    /**
     * Sequence the next snapshot of a knowledge base takes.
     *
     * @param kbId knowledge base business id
     * @return highest sequence recorded plus one, {@code 1} for the first snapshot
     */
    public int nextSequence(String kbId) {
        List<IndexRegistry> rows = indexRegistryMapper.selectList(new LambdaQueryWrapper<IndexRegistry>()
                .eq(IndexRegistry::getKbId, kbId));
        int highest = 0;
        for (IndexRegistry row : rows) {
            highest = Math.max(highest, indexNaming.snapshotSequenceOf(row.getSnapshotVersion()));
        }
        return highest == 0 ? FIRST_SEQUENCE : highest + 1;
    }

    /**
     * Owning tenant of a knowledge base, so a snapshot of a base outside the default tenant carries
     * the same tenant segment its live indexes do.
     *
     * @param kbId knowledge base business id
     * @return owning tenant business id, or {@code null} for the default tenant
     */
    private String tenantOf(String kbId) {
        KnowledgeBase base = knowledgeBaseMapper.selectOne(new LambdaQueryWrapper<KnowledgeBase>()
                .select(KnowledgeBase::getTenantId)
                .eq(KnowledgeBase::getKbId, kbId)
                .last("limit 1"));
        return base == null ? null : base.getTenantId();
    }

    /**
     * Registers one snapshot index as being built.
     *
     * <p>The schema version and the embedding identity are copied from the source target rather than read from
     * the current provider configuration: a clone reproduces the mapping of the index it came from, so the row
     * has to describe that mapping even after the knowledge base switched embedding model.
     *
     * @param kbId            knowledge base business id
     * @param source          live target the snapshot was taken from
     * @param snapshotName    physical name of the snapshot
     * @param snapshotSegment snapshot segment of that name
     */
    private void register(String kbId, IndexTarget source, String snapshotName, String snapshotSegment) {
        IndexRegistry sourceRow = indexRegistryMapper.selectOne(new LambdaQueryWrapper<IndexRegistry>()
                .eq(IndexRegistry::getPhysicalIndexName, source.physicalIndexName())
                .last("limit 1"));
        IndexRegistry registry = new IndexRegistry();
        registry.setKbId(kbId);
        registry.setEngine(source.engine().code());
        registry.setPhysicalIndexName(snapshotName);
        // The alias column records which alias family the snapshot descends from; it is documentation, not a
        // binding, and is_current says so.
        registry.setAliasName(source.aliasName());
        registry.setIsCurrent(NOT_CURRENT);
        registry.setEmbeddingProvider(sourceRow == null ? null : sourceRow.getEmbeddingProvider());
        registry.setEmbeddingModel(sourceRow == null ? null : sourceRow.getEmbeddingModel());
        registry.setEmbeddingVersion(source.embeddingSegment());
        registry.setSnapshotVersion(snapshotSegment);
        registry.setSchemaVersion(sourceRow == null
                ? KbConstants.INDEX_SCHEMA_VERSION : sourceRow.getSchemaVersion());
        registry.setStatus(IndexRegistryStatus.BUILDING);
        indexRegistryMapper.insert(registry);
    }
}
