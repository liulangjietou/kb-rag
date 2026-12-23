package io.kbrag.app.index;

import io.kbrag.app.support.MybatisLambdaCache;
import io.kbrag.domain.entity.Chunk;
import io.kbrag.domain.entity.Document;
import io.kbrag.domain.entity.DocumentVersion;
import io.kbrag.domain.mapper.ChunkMapper;
import io.kbrag.domain.service.BizIdGenerator;
import io.kbrag.domain.service.ParentTextRedactor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VersionArtifactReuserTest {

    private static final String PARENT_TEXT = "禁用内容正常内容";

    private final ChunkMapper chunkMapper = mock(ChunkMapper.class);
    private final BizIdGenerator ids = mock(BizIdGenerator.class);
    private final VersionArtifactReuser reuser = new VersionArtifactReuser(chunkMapper, ids);
    private final ChunkGeneration generation = new ChunkGeneration();

    @BeforeEach
    void setUp() {
        MybatisLambdaCache.register(Chunk.class);
        when(ids.chunkId()).thenReturn("p2", "c2", "s2");
        when(chunkMapper.selectList(any())).thenReturn(List.of(
                chunk("p1", null, PARENT_TEXT, 1, null, null),
                chunk("c1", "p1", "禁用内容", 0, 0, 4),
                chunk("s1", "p1", "正常内容", 1, 4, 8)));
    }

    @Test
    void shouldKeepADisabledPassageRedactableAfterTheGenerationIsReused() {
        Chunk disabled = copy().get(0);

        ParentTextRedactor.Redaction redaction = new ParentTextRedactor().redact(PARENT_TEXT, List.of(
                new ParentTextRedactor.Span(disabled.getParentStartOffset(), disabled.getParentEndOffset())));

        assertEquals(0, disabled.getEnabled());
        assertFalse(redaction.text().contains("禁用内容正常"));
        assertTrue(redaction.text().endsWith("正常内容"));
    }

    @Test
    void shouldDropThePositionTogetherWithAParentLinkThatCannotBeResolved() {
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk("c1", "gone", "孤儿", 1, 0, 2)));

        Chunk orphan = copy().get(0);

        assertNull(orphan.getParentId());
        assertNull(orphan.getParentStartOffset());
        assertNull(orphan.getParentEndOffset());
    }

    @Test
    void shouldRegisterParentsAndChildrenInTheGeneration() {
        copy();

        assertEquals(List.of("p2", "c2", "s2"), generation.chunkIds());
    }

    private List<Chunk> copy() {
        return reuser.copyChunks(new Document(), new DocumentVersion(), "dv_source", false, generation);
    }

    private static Chunk chunk(String id, String parentId, String content, int enabled, Integer start, Integer end) {
        Chunk chunk = new Chunk();
        chunk.setChunkId(id);
        chunk.setParentId(parentId);
        chunk.setContent(content);
        chunk.setEnabled(enabled);
        chunk.setParentStartOffset(start);
        chunk.setParentEndOffset(end);
        return chunk;
    }
}
