package io.kbrag.app.index;

import io.kbrag.app.kb.KnowledgeBaseService;
import io.kbrag.domain.config.KbProperties;
import io.kbrag.domain.entity.Chunk;
import io.kbrag.domain.entity.ChunkIndexSync;
import io.kbrag.domain.entity.KnowledgeBase;
import io.kbrag.domain.enums.ChunkType;
import io.kbrag.domain.enums.IndexSyncStatus;
import io.kbrag.domain.enums.VectorEngine;
import io.kbrag.domain.mapper.ChunkIndexSyncMapper;
import io.kbrag.domain.mapper.ChunkMapper;
import io.kbrag.domain.port.EmbeddingProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Covers the compensation scan with every collaborator stubbed: the grouping that decides how many
 * engine writes and embedding calls one pass costs, and the abandonment of a row that keeps failing.
 *
 * @author owlzhangfq@gmail.com
 */
class IndexSyncCompensationServiceTest {

    private static final String KB_ID = "kb_test";
    private static final String ES_INDEX = "kb_test_tev4_v1";
    private static final String MM_INDEX = "kb_test_mm_v1";
    private static final String QDRANT_INDEX = "kb_test_tev4_v1_qdrant";

    private ChunkIndexSyncMapper chunkIndexSyncMapper;
    private ChunkMapper chunkMapper;
    private IndexAliasManager indexAliasManager;
    private MultimodalIndexManager multimodalIndexManager;
    private ChunkIndexWriter chunkIndexWriter;
    private EmbeddingProvider embeddingProvider;
    private KnowledgeBaseService knowledgeBaseService;
    private KbProperties properties;
    private IndexSyncCompensationService service;

    @BeforeEach
    void setUp() {
        chunkIndexSyncMapper = mock(ChunkIndexSyncMapper.class);
        chunkMapper = mock(ChunkMapper.class);
        indexAliasManager = mock(IndexAliasManager.class);
        multimodalIndexManager = mock(MultimodalIndexManager.class);
        chunkIndexWriter = mock(ChunkIndexWriter.class);
        embeddingProvider = mock(EmbeddingProvider.class);
        knowledgeBaseService = mock(KnowledgeBaseService.class);
        KnowledgeBase base = new KnowledgeBase();
        base.setKbId(KB_ID);
        base.setTenantId("tnt_default0000000");
        when(knowledgeBaseService.find(KB_ID)).thenReturn(base);
        properties = new KbProperties();
        service = new IndexSyncCompensationService(chunkIndexSyncMapper, chunkMapper, indexAliasManager,
                multimodalIndexManager, chunkIndexWriter, embeddingProvider, knowledgeBaseService, properties);
    }

    @Test
    void shouldGroupRowsByPhysicalIndex() {
        List<ChunkIndexSync> rows = List.of(
                syncRow(1L, "ck_1", ES_INDEX),
                syncRow(2L, "ck_2", QDRANT_INDEX),
                syncRow(3L, "ck_3", ES_INDEX));

        Map<String, List<ChunkIndexSync>> grouped = service.groupByPhysicalIndex(rows);

        assertEquals(2, grouped.size());
        assertEquals(List.of("ck_1", "ck_3"),
                grouped.get(ES_INDEX).stream().map(ChunkIndexSync::getChunkId).toList());
        assertEquals(List.of("ck_2"),
                grouped.get(QDRANT_INDEX).stream().map(ChunkIndexSync::getChunkId).toList());
        // Insertion order makes a scan reproducible, which is what lets a failure be replayed.
        assertEquals(List.of(ES_INDEX, QDRANT_INDEX), List.copyOf(grouped.keySet()));
    }

    @Test
    void shouldReplayOneWritePerIndexGroup() {
        when(chunkIndexSyncMapper.selectList(any())).thenReturn(List.of(
                syncRow(1L, "ck_1", ES_INDEX),
                syncRow(2L, "ck_2", ES_INDEX),
                syncRow(3L, "ck_3", QDRANT_INDEX)));
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk("ck_1"), chunk("ck_2"), chunk("ck_3")));
        when(indexAliasManager.resolveTargets(KB_ID)).thenReturn(List.of(
                new IndexTarget(VectorEngine.ES, ES_INDEX, "kb_test_es", "bm25", false, 0),
                new IndexTarget(VectorEngine.QDRANT, QDRANT_INDEX, "kb_test_qdrant", "tev4", true, 1024)));
        when(embeddingProvider.isConfigured()).thenReturn(true);
        when(embeddingProvider.maxBatchSize()).thenReturn(10);
        when(embeddingProvider.embed(any())).thenReturn(List.of(new float[]{0.1f}));

        int repaired = service.compensate();

        assertEquals(3, repaired);
        ArgumentCaptor<IndexTarget> targets = ArgumentCaptor.forClass(IndexTarget.class);
        verify(chunkIndexWriter, times(2)).writeTarget(targets.capture(), any(), any());
        assertEquals(List.of(ES_INDEX, QDRANT_INDEX),
                targets.getAllValues().stream().map(IndexTarget::physicalIndexName).toList());
        // Only the vector carrying target pays for an embedding call; the vector is not kept in MySQL,
        // so it can only be recomputed, and grouping by chunk would have paid twice.
        verify(embeddingProvider, times(1)).embed(any());
    }

    @Test
    void shouldNotEmbedForAFullTextOnlyTarget() {
        when(chunkIndexSyncMapper.selectList(any())).thenReturn(List.of(syncRow(1L, "ck_1", ES_INDEX)));
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk("ck_1")));
        when(indexAliasManager.resolveTargets(KB_ID)).thenReturn(List.of(
                new IndexTarget(VectorEngine.ES, ES_INDEX, "kb_test_es", "bm25", false, 0)));

        assertEquals(1, service.compensate());
        verify(embeddingProvider, never()).embed(any());
    }

    @Test
    void shouldForgetARowWhoseChunkIsGone() {
        when(chunkIndexSyncMapper.selectList(any())).thenReturn(List.of(syncRow(7L, "ck_gone", ES_INDEX)));
        when(chunkMapper.selectList(any())).thenReturn(List.of());

        assertEquals(0, service.compensate());
        // The fact source dropped the chunk, so there is nothing to replay and the row is noise.
        verify(chunkIndexSyncMapper, times(1)).deleteById(7L);
        verify(chunkIndexWriter, never()).writeTarget(any(), any(), any());
    }

    @Test
    void shouldCountFailedAttemptsAndKeepTheRowForTheNextPass() {
        when(chunkIndexSyncMapper.selectList(any())).thenReturn(List.of(syncRow(1L, "ck_1", ES_INDEX)));
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk("ck_1")));
        when(indexAliasManager.resolveTargets(KB_ID)).thenReturn(List.of(
                new IndexTarget(VectorEngine.ES, ES_INDEX, "kb_test_es", "bm25", false, 0)));
        org.mockito.Mockito.doThrow(new IllegalStateException("engine unreachable"))
                .when(chunkIndexWriter).writeTarget(any(), any(), any());

        assertEquals(0, service.compensate());
        verify(chunkIndexWriter, times(1)).markFailed(eq("ck_1"), eq(ES_INDEX), eq(1));
    }

    @Test
    void shouldReplayTheMultimodalIndexFromTheImages() {
        when(chunkIndexSyncMapper.selectList(any())).thenReturn(List.of(
                syncRow(1L, "ck_1", MM_INDEX), syncRow(2L, "ck_unreadable", MM_INDEX)));
        List<Chunk> chunks = List.of(chunk("ck_1"), chunk("ck_unreadable"));
        when(chunkMapper.selectList(any())).thenReturn(chunks);
        when(indexAliasManager.resolveTargets(KB_ID)).thenReturn(List.of(
                new IndexTarget(VectorEngine.ES, ES_INDEX, "kb_test_es", "bm25", false, 0)));
        when(multimodalIndexManager.currentPhysicalName(KB_ID)).thenReturn(MM_INDEX);
        when(multimodalIndexManager.replay(KB_ID, chunks)).thenReturn(Set.of("ck_1"));

        assertEquals(1, service.compensate());

        // 正文向量写进多模态索引会得到一个能查但毫无意义的结果，因此绝不能走文本嵌入。
        verify(embeddingProvider, never()).embed(any());
        verify(chunkIndexWriter).markFailed("ck_unreadable", MM_INDEX, 1);
        verify(chunkIndexWriter, never()).markFailed(eq("ck_1"), anyString(), anyInt());
    }

    @Test
    void shouldCountAnAttemptWhenNoTargetMatchesTheIndex() {
        when(chunkIndexSyncMapper.selectList(any())).thenReturn(List.of(syncRow(1L, "ck_1", "kb_test_dropped")));
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk("ck_1")));
        when(indexAliasManager.resolveTargets(KB_ID)).thenReturn(List.of(
                new IndexTarget(VectorEngine.ES, ES_INDEX, "kb_test_es", "bm25", false, 0)));

        assertEquals(0, service.compensate());
        verify(chunkIndexWriter, never()).writeTarget(any(), any(), any());
        // 不推进重试次数的话，这一行会永远排在批次最前面，后面的正常记录再也得不到补偿。
        verify(chunkIndexWriter).markFailed("ck_1", "kb_test_dropped", 1);
    }

    @Test
    void shouldDoNothingWithoutPendingRows() {
        when(chunkIndexSyncMapper.selectList(any())).thenReturn(List.of());

        assertEquals(0, service.compensate());
        verify(chunkMapper, never()).selectList(any());
    }

    @Test
    void shouldStayIdleWhileTheScanIsDisabled() {
        properties.getSync().setCompensationEnabled(false);

        service.scan();

        verify(chunkIndexSyncMapper, never()).selectList(any());
    }

    @Test
    void shouldSwallowFailuresOfTheScheduledEntryPoint() {
        when(chunkIndexSyncMapper.selectList(any())).thenThrow(new IllegalStateException("database down"));

        // A scheduled method that throws stops being scheduled in some containers; the scan has to
        // survive its own failures to keep repairing later.
        service.scan();
        assertTrue(true);
    }

    private ChunkIndexSync syncRow(long id, String chunkId, String physicalIndexName) {
        ChunkIndexSync row = new ChunkIndexSync();
        row.setId(id);
        row.setChunkId(chunkId);
        row.setPhysicalIndexName(physicalIndexName);
        row.setEngine(VectorEngine.ES.code());
        row.setStatus(IndexSyncStatus.FAILED);
        row.setRetryCount(0);
        return row;
    }

    private Chunk chunk(String chunkId) {
        Chunk chunk = new Chunk();
        chunk.setChunkId(chunkId);
        chunk.setKbId(KB_ID);
        chunk.setDocId("doc_test");
        chunk.setDocumentVersionId("dv_test");
        chunk.setContent("content of " + chunkId);
        chunk.setChunkType(ChunkType.TEXT);
        chunk.setEnabled(1);
        chunk.setSeq(0);
        return chunk;
    }
}
