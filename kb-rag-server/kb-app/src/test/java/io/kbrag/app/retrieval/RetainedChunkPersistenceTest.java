package io.kbrag.app.retrieval;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import io.kbrag.domain.config.KbTenantLineHandler;
import io.kbrag.domain.config.MybatisPlusConfig;
import io.kbrag.domain.entity.Chunk;
import io.kbrag.domain.enums.ChunkType;
import io.kbrag.domain.enums.EmbeddingStatus;
import io.kbrag.domain.mapper.ChunkMapper;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 用真实 SQL 验证发布快照读取已换代分片的边界：重建后仍可读，文档删除后必须不可读。 */
class RetainedChunkPersistenceTest {

    private static final String DOC = "doc_1";
    private static final String DELETED_DOC = "doc_deleted";
    private static final String VERSION = "dv_current";
    private static final String OLD_VERSION = "dv_old";

    private JdbcTemplate jdbc;
    private SqlSession session;
    private ChunkMapper chunks;

    @BeforeEach
    void setUp() {
        var source = new DriverManagerDataSource(
                "jdbc:h2:mem:chunks_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE t_kb_document (id BIGINT AUTO_INCREMENT PRIMARY KEY, doc_id VARCHAR(64), "
                + "deleted TINYINT DEFAULT 0)");
        jdbc.execute("CREATE TABLE t_kb_chunk (id BIGINT AUTO_INCREMENT PRIMARY KEY, chunk_id VARCHAR(64) UNIQUE, "
                + "kb_id VARCHAR(64), doc_id VARCHAR(64), document_version_id VARCHAR(64), content TEXT, "
                + "chunk_text_hash VARCHAR(64), parent_id VARCHAR(64), parent_start_offset INT, "
                + "parent_end_offset INT, seq INT DEFAULT 0, chunk_type VARCHAR(32), enabled TINYINT DEFAULT 1, "
                + "embedding_status VARCHAR(32), metadata TEXT, created_at DATETIME, updated_at DATETIME, "
                + "lock_version INT DEFAULT 0, deleted TINYINT DEFAULT 0)");
        jdbc.update("INSERT INTO t_kb_document (doc_id, deleted) VALUES (?, 0), (?, 1)", DOC, DELETED_DOC);
        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setEnvironment(new Environment("test", new JdbcTransactionFactory(), source));
        GlobalConfigUtils.setGlobalConfig(configuration,
                new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig()));
        configuration.addInterceptor(new MybatisPlusConfig().mybatisPlusInterceptor(new KbTenantLineHandler()));
        configuration.addMapper(ChunkMapper.class);
        session = new MybatisSqlSessionFactoryBuilder().build(configuration).openSession(true);
        chunks = session.getMapper(ChunkMapper.class);
    }

    @AfterEach
    void tearDown() {
        session.close();
    }

    @Test
    void shouldReadRetiredRowsButNeverTheRowsOfADeletedDocument() {
        seed("ck_live", DOC, VERSION, "h1", null, 1, 0);
        seed("ck_retired", DOC, VERSION, "h2", null, 1, 1);
        seed("ck_doc_deleted", DELETED_DOC, VERSION, "h3", null, 1, 1);

        List<Chunk> rows = chunks.selectRetainedByChunkIds(
                List.of("ck_live", "ck_retired", "ck_doc_deleted"));

        assertEquals(Set.of("ck_live", "ck_retired"), ids(rows));
        assertEquals(ChunkType.TEXT, rows.get(0).getChunkType());
        assertEquals(EmbeddingStatus.DONE, rows.get(0).getEmbeddingStatus());
        assertEquals(DOC, rows.get(0).getDocId());
    }

    @Test
    void shouldFindTheDisabledChildrenOfARetiredParent() {
        seed("ck_off", DOC, VERSION, "h1", "ck_parent", 0, 1);
        seed("ck_on", DOC, VERSION, "h2", "ck_parent", 1, 1);

        assertEquals(Set.of("ck_off"), ids(chunks.selectRetainedDisabledChildren(List.of("ck_parent"))));
    }

    @Test
    void shouldMatchSupersededTwinsWithoutTouchingDuplicatesOfTheCurrentGeneration() {
        seed("ck_current", DOC, VERSION, "h1", null, 1, 0);
        seed("ck_same_text_elsewhere", DOC, VERSION, "h1", null, 1, 0);
        seed("ck_retired", DOC, VERSION, "h1", null, 1, 1);
        seed("ck_retired_child", DOC, VERSION, "h_child", "ck_retired", 1, 1);
        seed("ck_old_version", DOC, OLD_VERSION, "h1", null, 1, 0);
        seed("ck_other_text", DOC, OLD_VERSION, "h9", null, 1, 0);
        seed("ck_other_doc", DELETED_DOC, OLD_VERSION, "h1", null, 1, 1);

        List<Chunk> twins = chunks.selectSupersededTwins(DOC, VERSION, List.of("h1"));

        assertEquals(Set.of("ck_retired", "ck_retired_child", "ck_old_version"), ids(twins));

        chunks.updateEnabledOfRetained(twins.stream().map(Chunk::getId).toList(), 0);

        assertTrue(jdbc.queryForList("SELECT chunk_id FROM t_kb_chunk WHERE enabled = 0", String.class)
                .containsAll(ids(twins)));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM t_kb_chunk WHERE enabled = 0", Integer.class));
    }

    private Set<String> ids(List<Chunk> rows) {
        return rows.stream().map(Chunk::getChunkId).collect(java.util.stream.Collectors.toSet());
    }

    private void seed(String chunkId, String docId, String versionId, String hash, String parentId, int enabled,
                      int deleted) {
        jdbc.update("INSERT INTO t_kb_chunk (chunk_id, kb_id, doc_id, document_version_id, content, "
                        + "chunk_text_hash, parent_id, chunk_type, enabled, embedding_status, deleted) "
                        + "VALUES (?, 'kb_1', ?, ?, 'text', ?, ?, 'TEXT', ?, 'DONE', ?)",
                chunkId, docId, versionId, hash, parentId, enabled, deleted);
    }
}
