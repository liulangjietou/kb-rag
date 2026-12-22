package io.kbrag.app.index;

import io.kbrag.app.support.MybatisLambdaCache;
import io.kbrag.domain.config.KbProperties;
import io.kbrag.domain.entity.IndexRegistry;
import io.kbrag.domain.entity.KnowledgeBase;
import io.kbrag.domain.enums.VectorEngine;
import io.kbrag.domain.mapper.IndexRegistryMapper;
import io.kbrag.domain.mapper.KnowledgeBaseMapper;
import io.kbrag.domain.port.EmbeddingProvider;
import io.kbrag.domain.port.FulltextStore;
import io.kbrag.domain.port.VectorStore;
import io.kbrag.domain.service.IndexNaming;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** 验证删除、启停、改标签覆盖到多模态索引，而不只是文本索引。 */
class IndexAliasManagerTest {

    private static final String KB_ID = "kb_alpha";
    private static final List<String> CHUNK_IDS = List.of("ck_1");

    private final IndexNaming naming = new IndexNaming();
    private final FulltextStore fulltextStore = mock(FulltextStore.class);
    private final VectorStore vectorStore = mock(VectorStore.class);
    private final IndexRegistryMapper registry = mock(IndexRegistryMapper.class);
    private final String textAlias = naming.alias(null, KB_ID, VectorEngine.ES);
    private final String multimodalAlias = naming.multimodalAlias(null, KB_ID);
    private IndexAliasManager manager;

    @BeforeEach
    void setUp() {
        MybatisLambdaCache.register(IndexRegistry.class, KnowledgeBase.class);
        // 未配置嵌入模型：文本侧只剩 BM25 索引，多出来的调用就只可能来自多模态索引。
        manager = new IndexAliasManager(new KbProperties(), naming, mock(EmbeddingProvider.class), fulltextStore,
                vectorStore, registry, mock(KnowledgeBaseMapper.class));
    }

    @Test
    void shouldMaintainTheMultimodalIndexTogetherWithTheTextIndex() {
        when(registry.selectList(any())).thenReturn(List.of(row(VectorEngine.QDRANT), row(VectorEngine.QDRANT)));

        manager.deleteEverywhere(KB_ID, CHUNK_IDS);
        manager.updateEnabledEverywhere(KB_ID, CHUNK_IDS, false);
        manager.updateTagIdsEverywhere(KB_ID, CHUNK_IDS, List.of("财务"));

        verify(fulltextStore).delete(textAlias, CHUNK_IDS);
        // 两代多模态索引共用一个别名，只应写一次。
        verify(vectorStore, times(1)).delete(multimodalAlias, CHUNK_IDS);
        verify(vectorStore, times(1)).updateEnabled(multimodalAlias, CHUNK_IDS, false);
        verify(vectorStore, times(1)).updateTagIds(multimodalAlias, CHUNK_IDS, List.of("财务"));
    }

    @Test
    void shouldNotTouchAMultimodalIndexThatWasNeverCreated() {
        when(registry.selectList(any())).thenReturn(List.of());

        manager.deleteEverywhere(KB_ID, CHUNK_IDS);

        verify(fulltextStore).delete(textAlias, CHUNK_IDS);
        verifyNoMoreInteractions(fulltextStore, vectorStore);
    }

    private IndexRegistry row(VectorEngine engine) {
        IndexRegistry row = new IndexRegistry();
        row.setKbId(KB_ID);
        row.setEngine(engine.code());
        row.setAliasName(multimodalAlias);
        return row;
    }
}
