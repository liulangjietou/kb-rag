package io.kbrag.app.index;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.kbrag.common.constant.KbConstants;
import io.kbrag.domain.config.KbProperties;
import io.kbrag.domain.entity.IndexRegistry;
import io.kbrag.domain.entity.KnowledgeBase;
import io.kbrag.domain.enums.IndexRegistryStatus;
import io.kbrag.domain.enums.VectorEngine;
import io.kbrag.domain.mapper.IndexRegistryMapper;
import io.kbrag.domain.mapper.KnowledgeBaseMapper;
import io.kbrag.domain.model.ChunkRecord;
import io.kbrag.domain.model.IndexSpec;
import io.kbrag.domain.port.EmbeddingProvider;
import io.kbrag.domain.port.FulltextStore;
import io.kbrag.domain.port.VectorStore;
import io.kbrag.domain.service.IndexNaming;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Owns physical index creation, alias binding and the registry rows behind them.
 *
 * <p>Every read and write in the service addresses an alias, never a physical index. The registry
 * table is the single source of truth of which physical index an alias currently points at, which is
 * what makes an embedding model switch or a snapshot publish the very same operation: create a new
 * physical index, backfill it, repoint the alias.
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IndexAliasManager {

    private static final int CURRENT = 1;

    private final KbProperties properties;
    private final IndexNaming indexNaming;
    private final EmbeddingProvider embeddingProvider;
    private final FulltextStore fulltextStore;
    private final VectorStore vectorStore;
    private final IndexRegistryMapper indexRegistryMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;

    /**
     * Resolves the write targets of a knowledge base for the current deployment shape.
     *
     * @param kbId knowledge base business id
     * @return targets in write order, Elasticsearch first
     */
    public List<IndexTarget> resolveTargets(String kbId) {
        VectorEngine engine = properties.getVector().resolved();
        boolean embeddingConfigured = embeddingProvider.isConfigured();
        String embeddingSegment = embeddingConfigured
                ? indexNaming.embeddingSegment(embeddingProvider.model())
                : KbConstants.EMBEDDING_SEGMENT_NONE;

        String tenantId = tenantOf(kbId);
        String fulltextIndex = indexNaming.fulltextPhysicalName(tenantId, kbId, engine, embeddingSegment);
        String fulltextAlias = indexNaming.alias(tenantId, kbId, VectorEngine.ES);

        List<IndexTarget> targets = new ArrayList<>(2);
        if (!embeddingConfigured) {
            targets.add(new IndexTarget(VectorEngine.ES, fulltextIndex, fulltextAlias,
                    KbConstants.EMBEDDING_SEGMENT_NONE, false, 0));
            return targets;
        }
        int dimension = embeddingProvider.dimension();
        if (engine == VectorEngine.ES) {
            // Lite mode: one Elasticsearch index serves BM25 and kNN, so it carries the vector field.
            targets.add(new IndexTarget(VectorEngine.ES, fulltextIndex, fulltextAlias,
                    embeddingSegment, true, dimension));
            return targets;
        }
        targets.add(new IndexTarget(VectorEngine.ES, fulltextIndex, fulltextAlias,
                KbConstants.EMBEDDING_SEGMENT_BM25, false, 0));
        targets.add(new IndexTarget(VectorEngine.QDRANT,
                indexNaming.vectorPhysicalName(tenantId, kbId, embeddingSegment),
                indexNaming.alias(tenantId, kbId, VectorEngine.QDRANT),
                embeddingSegment,
                true,
                dimension));
        return targets;
    }

    /**
     * Alias of the BM25 route.
     *
     * @param kbId knowledge base business id
     * @return Elasticsearch alias
     */
    public String fulltextAlias(String kbId) {
        return indexNaming.alias(tenantOf(kbId), kbId, VectorEngine.ES);
    }

    /**
     * Alias of the vector route.
     *
     * @param kbId knowledge base business id
     * @return alias of the configured vector engine, or {@code null} in zero key mode
     */
    public String vectorAlias(String kbId) {
        if (!embeddingProvider.isConfigured()) {
            return null;
        }
        return indexNaming.alias(tenantOf(kbId), kbId, properties.getVector().resolved());
    }

    /**
     * Owning tenant of a knowledge base, threaded into every name so a base outside the default
     * tenant gets the tenant segment of the M16 naming scheme.
     *
     * <p>A base the fenced query cannot see - or a legacy id already deleted - yields {@code null},
     * which the naming treats as the default tenant and therefore as the historical names.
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
     * Creates every physical index of a knowledge base, binds the aliases and registers the rows.
     * Safe to call on every upload.
     *
     * @param kbId knowledge base business id
     * @return the targets that were ensured
     */
    public List<IndexTarget> ensureIndexes(String kbId) {
        List<IndexTarget> targets = resolveTargets(kbId);
        for (IndexTarget target : targets) {
            IndexSpec spec = IndexSpec.builder()
                    .physicalIndexName(target.physicalIndexName())
                    .aliasName(target.aliasName())
                    .dimension(target.carriesVector() ? target.dimension() : null)
                    .schemaVersion(KbConstants.INDEX_SCHEMA_VERSION)
                    .build();
            if (target.engine() == VectorEngine.ES) {
                fulltextStore.ensureIndex(spec);
            } else {
                vectorStore.ensureIndex(spec);
            }
            register(kbId, target);
        }
        return targets;
    }

    /**
     * Writes chunk records to a target through its alias, including the vector only when the target
     * declares a vector field.
     *
     * @param target  write target
     * @param records records to write
     */
    public void write(IndexTarget target, List<ChunkRecord> records) {
        if (CollectionUtils.isEmpty(records)) {
            return;
        }
        if (target.engine() == VectorEngine.ES) {
            fulltextStore.upsert(target.aliasName(), records);
        } else {
            vectorStore.upsert(target.aliasName(), records);
        }
    }

    /**
     * Removes chunks from every target of a knowledge base, used before rebuilding a version.
     *
     * @param kbId     knowledge base business id
     * @param chunkIds chunk ids to remove
     */
    public void deleteEverywhere(String kbId, List<String> chunkIds) {
        if (CollectionUtils.isEmpty(chunkIds)) {
            return;
        }
        for (IndexAlias alias : maintainedAliases(kbId)) {
            if (alias.engine() == VectorEngine.ES) {
                fulltextStore.delete(alias.name(), chunkIds);
            } else {
                vectorStore.delete(alias.name(), chunkIds);
            }
        }
    }

    /**
     * Mirrors the retrieval switch of chunks into every target of a knowledge base.
     *
     * <p>Deliberately not expressed as a write: an upsert replaces the whole engine document, and in
     * lite mode that document also carries the embedding, which no MySQL row can supply. Flipping the
     * flag on its own is what makes disabling a chunk free of a re-embedding.
     *
     * @param kbId     knowledge base business id
     * @param chunkIds chunk ids to update, ignored when empty
     * @param enabled  new retrieval switch value
     */
    public void updateEnabledEverywhere(String kbId, List<String> chunkIds, boolean enabled) {
        if (CollectionUtils.isEmpty(chunkIds)) {
            return;
        }
        for (IndexAlias alias : maintainedAliases(kbId)) {
            if (alias.engine() == VectorEngine.ES) {
                fulltextStore.updateEnabled(alias.name(), chunkIds, enabled);
            } else {
                vectorStore.updateEnabled(alias.name(), chunkIds, enabled);
            }
        }
    }

    /**
     * 把文档标签同步到知识库的每个索引，不重写正文与向量。
     *
     * @param kbId     knowledge base business id
     * @param chunkIds chunk ids to update, ignored when empty
     * @param tagIds   新的标签集合，空集合表示清空
     */
    public void updateTagIdsEverywhere(String kbId, List<String> chunkIds, List<String> tagIds) {
        if (CollectionUtils.isEmpty(chunkIds)) {
            return;
        }
        for (IndexAlias alias : maintainedAliases(kbId)) {
            if (alias.engine() == VectorEngine.ES) {
                fulltextStore.updateTagIds(alias.name(), chunkIds, tagIds);
            } else {
                vectorStore.updateTagIds(alias.name(), chunkIds, tagIds);
            }
        }
    }

    /**
     * 删除、启停、改标签必须覆盖的全部别名：文本索引加上已建立的多模态索引。
     *
     * <p>多模态索引从登记表读取，而不是看当前开关：知识库关掉多模态之后索引仍在，重新打开时不能让期间
     * 被删除或禁用的图片分片重新出现。
     *
     * @param kbId knowledge base business id
     * @return 去重后的别名
     */
    private Set<IndexAlias> maintainedAliases(String kbId) {
        Set<IndexAlias> aliases = new LinkedHashSet<>();
        resolveTargets(kbId).forEach(target -> aliases.add(new IndexAlias(target.engine(), target.aliasName())));
        indexRegistryMapper.selectList(new LambdaQueryWrapper<IndexRegistry>()
                        .eq(IndexRegistry::getKbId, kbId)
                        .eq(IndexRegistry::getAliasName, indexNaming.multimodalAlias(tenantOf(kbId), kbId))
                        .eq(IndexRegistry::getStatus, IndexRegistryStatus.ACTIVE))
                .forEach(row -> aliases.add(
                        new IndexAlias(VectorEngine.from(row.getEngine()), row.getAliasName())));
        return aliases;
    }

    private record IndexAlias(VectorEngine engine, String name) {
    }

    private void register(String kbId, IndexTarget target) {
        IndexRegistry existing = indexRegistryMapper.selectOne(new LambdaQueryWrapper<IndexRegistry>()
                .eq(IndexRegistry::getPhysicalIndexName, target.physicalIndexName())
                .last("limit 1"));
        if (existing != null) {
            return;
        }
        IndexRegistry registry = new IndexRegistry();
        registry.setKbId(kbId);
        registry.setEngine(target.engine().code());
        registry.setPhysicalIndexName(target.physicalIndexName());
        registry.setAliasName(target.aliasName());
        registry.setIsCurrent(CURRENT);
        registry.setEmbeddingProvider(embeddingProvider.providerName());
        registry.setEmbeddingModel(embeddingProvider.model());
        registry.setEmbeddingVersion(target.embeddingSegment());
        registry.setSnapshotVersion(KbConstants.SNAPSHOT_SEGMENT_V1);
        registry.setSchemaVersion(KbConstants.INDEX_SCHEMA_VERSION);
        registry.setStatus(IndexRegistryStatus.ACTIVE);
        indexRegistryMapper.insert(registry);
        log.info("index registered, kbId={}, engine={}, index={}, alias={}",
                kbId, target.engine().code(), target.physicalIndexName(), target.aliasName());
    }
}
