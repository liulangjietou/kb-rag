package io.kbrag.app.index;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import io.kbrag.app.kb.KnowledgeBaseService;
import io.kbrag.domain.config.KbProperties;
import io.kbrag.domain.config.KbTenantLineHandler;
import io.kbrag.domain.config.MybatisPlusConfig;
import io.kbrag.domain.context.ModelUsageContextHolder;
import io.kbrag.domain.entity.KnowledgeBase;
import io.kbrag.domain.mapper.DocumentMapper;
import io.kbrag.domain.mapper.DocumentVersionMapper;
import io.kbrag.domain.mapper.KbTaskMapper;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 用真实 SQL 验证哪些文档会被续跑：判断条件基本都在查询里，mock 掉 mapper 等于什么都没测。 */
class IndexRecoveryServiceTest {

    private static final String KB_ID = "kb_1";
    private static final String TENANT_ID = "tn_1";
    private static final LocalDateTime LONG_AGO = LocalDateTime.now().minusHours(2);

    private final IndexPipelineService pipeline = mock(IndexPipelineService.class);
    private final IndexTaskDispatcher dispatcher = mock(IndexTaskDispatcher.class);
    private final KnowledgeBaseService knowledgeBases = mock(KnowledgeBaseService.class);
    private final KbProperties properties = new KbProperties();
    private JdbcTemplate jdbc;
    private SqlSession session;
    private IndexRecoveryService service;

    @BeforeEach
    void setUp() {
        var source = new DriverManagerDataSource(
                "jdbc:h2:mem:recovery_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE t_kb_document (id BIGINT AUTO_INCREMENT PRIMARY KEY, doc_id VARCHAR(1024"
                + "), kb_id VARCHAR(1024), file_name VARCHAR(1024), file_ext VARCHAR(1024), file_size IN"
                + "T DEFAULT 0, current_version_id VARCHAR(1024), process_status VARCHAR(1024), visibili"
                + "ty VARCHAR(1024), publish_status VARCHAR(1024), review_note VARCHAR(1024), effective_"
                + "at DATETIME, expires_at DATETIME, trashed INT DEFAULT 0, trashed_at DATETIME, config_"
                + "stale INT DEFAULT 0, fail_reason VARCHAR(1024), source_key VARCHAR(1024), tag_ids VAR"
                + "CHAR(1024), created_at DATETIME, updated_at DATETIME, lock_version INT DEFAULT 0, del"
                + "eted TINYINT DEFAULT 0)");
        jdbc.execute("CREATE TABLE t_kb_document_version (id BIGINT AUTO_INCREMENT PRIMARY KEY, version_id "
                + "VARCHAR(1024), doc_id VARCHAR(1024), version INT DEFAULT 0, minio_object VARCHAR(1024"
                + "), parsed_object VARCHAR(1024), content_hash VARCHAR(1024), parse_fingerprint VARCHAR"
                + "(1024), chunk_fingerprint VARCHAR(1024), embedding_version VARCHAR(1024), status VARC"
                + "HAR(1024), active_flag INT DEFAULT 0, changelog VARCHAR(1024), created_at DATETIME, u"
                + "pdated_at DATETIME, lock_version INT DEFAULT 0, deleted TINYINT DEFAULT 0)");
        jdbc.execute("CREATE TABLE t_kb_task (id BIGINT AUTO_INCREMENT PRIMARY KEY, task_id VARCHAR(1024), "
                + "task_type VARCHAR(1024), biz_id VARCHAR(1024), status VARCHAR(1024), retry_count INT "
                + "DEFAULT 0, fail_reason VARCHAR(1024), progress INT DEFAULT 0, skipped_count INT DEFAU"
                + "LT 0, interrupted_count INT DEFAULT 0, created_at DATETIME, updated_at DATETIME, lock"
                + "_version INT DEFAULT 0, deleted TINYINT DEFAULT 0)");
        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setEnvironment(new Environment("test", new JdbcTransactionFactory(), source));
        GlobalConfigUtils.setGlobalConfig(configuration,
                new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig()));
        configuration.addInterceptor(new MybatisPlusConfig().mybatisPlusInterceptor(new KbTenantLineHandler()));
        configuration.addMapper(DocumentMapper.class);
        configuration.addMapper(DocumentVersionMapper.class);
        configuration.addMapper(KbTaskMapper.class);
        session = new MybatisSqlSessionFactoryBuilder().build(configuration).openSession(true);
        KnowledgeBase base = new KnowledgeBase();
        base.setTenantId(TENANT_ID);
        when(knowledgeBases.find(KB_ID)).thenReturn(base);
        service = new IndexRecoveryService(session.getMapper(DocumentMapper.class),
                session.getMapper(DocumentVersionMapper.class), session.getMapper(KbTaskMapper.class),
                knowledgeBases, pipeline, dispatcher, properties);
    }

    @AfterEach
    void tearDown() {
        session.close();
        jdbc.execute("SHUTDOWN");
    }

    @Test
    void shouldResumeAFirstBuildAndARebuildEachThroughItsOwnRoute() {
        document("doc_new", "UPLOADED", null, LONG_AGO);
        version("dv_new", "doc_new", "BUILDING");
        document("doc_live", "INDEXING", "dv_live", LONG_AGO);
        version("dv_live", "doc_live", "ACTIVE");
        task("dv_live", "REBUILD", "RUNNING", 0);
        doAnswer(invocation -> {
            assertEquals(TENANT_ID, ModelUsageContextHolder.get().tenantId());
            return null;
        }).when(pipeline).submit("dv_new");

        assertEquals(2, service.recover());

        verify(pipeline).submit("dv_new");
        verify(pipeline).submitRebuild("dv_live");
        assertEquals("FAILED", taskColumn("dv_live", "status"));
        assertEquals("1", taskColumn("dv_live", "interrupted_count"));
    }

    @Test
    void shouldLeaveEverythingThatIsStillMovingOrWaitingForAPerson() {
        document("doc_queued", "UPLOADED", null, LONG_AGO);
        version("dv_queued", "doc_queued", "BUILDING");
        when(dispatcher.isInFlight("dv_queued")).thenReturn(true);
        document("doc_recent", "PARSING", null, LocalDateTime.now());
        version("dv_recent", "doc_recent", "BUILDING");
        document("doc_confirm", "PENDING_CONFIRM", null, LONG_AGO);
        version("dv_confirm", "doc_confirm", "BUILDING");
        document("doc_done", "INDEXED", "dv_done", LONG_AGO);
        document("doc_trashed", "PARSING", null, LONG_AGO);
        version("dv_trashed", "doc_trashed", "BUILDING");
        jdbc.update("UPDATE t_kb_document SET trashed = 1 WHERE doc_id = 'doc_trashed'");

        assertEquals(0, service.recover());

        verifyNoInteractions(pipeline);
    }

    @Test
    void shouldReachInterruptedDocumentsBehindALongLocalQueue() {
        for (int i = 0; i < 250; i++) {
            document("doc_q" + i, "UPLOADED", null, LONG_AGO);
            version("dv_q" + i, "doc_q" + i, "BUILDING");
            when(dispatcher.isInFlight("dv_q" + i)).thenReturn(true);
        }
        document("doc_lost", "PARSING", null, LONG_AGO);
        version("dv_lost", "doc_lost", "BUILDING");

        assertEquals(1, service.recover());

        verify(pipeline).submit("dv_lost");
    }

    @Test
    void shouldStopResumingADocumentThatKeepsKillingTheProcess() {
        document("doc_poison", "PARSING", null, LONG_AGO);
        version("dv_poison", "doc_poison", "BUILDING");
        task("dv_poison", "INDEX", "RUNNING", properties.getIndex().getMaxInterruptions() - 1);

        assertEquals(0, service.recover());

        verify(pipeline, never()).submit(anyString());
        assertEquals("INDEX_FAILED", jdbc.queryForObject(
                "SELECT process_status FROM t_kb_document WHERE doc_id = 'doc_poison'", String.class));
        assertEquals("BUILD_FAILED", jdbc.queryForObject(
                "SELECT status FROM t_kb_document_version WHERE version_id = 'dv_poison'", String.class));
        // 人工重新索引是一次全新的尝试。
        assertEquals("0", taskColumn("dv_poison", "interrupted_count"));
    }

    @Test
    void shouldResumeAQueuedRollbackWhoseOnlyTraceIsItsTaskRow() {
        document("doc_1", "INDEXED", "dv_current", LONG_AGO);
        version("dv_archived", "doc_1", "ARCHIVED");
        task("dv_archived", "REBUILD", "PENDING", 0);

        assertEquals(1, service.recover());

        verify(pipeline).submitRestore("dv_archived");
        // 还没开始执行，不算一次中断。
        assertEquals("0", taskColumn("dv_archived", "interrupted_count"));
    }

    @Test
    void shouldResumeANewVersionThatWasLostWhileThePreviousOneKeptServing() {
        document("doc_1", "INDEXED", "dv_1", LONG_AGO);
        version("dv_1", "doc_1", "ACTIVE");
        // v2 已上传、线程还没开工就停机：文档仍显示旧版本的状态，也没有任务行。
        version("dv_2", "doc_1", "BUILDING");

        assertEquals(1, service.recover());

        verify(pipeline).submit("dv_2");
    }

    @Test
    void shouldCloseALostVersionInsteadOfLettingItReplaceANewerOne() {
        document("doc_1", "INDEXED", "dv_3", LONG_AGO);
        version("dv_2", "doc_1", "BUILDING");
        version("dv_3", "doc_1", "ACTIVE");

        assertEquals(0, service.recover());

        verifyNoInteractions(pipeline);
        assertEquals("BUILD_FAILED", jdbc.queryForObject(
                "SELECT status FROM t_kb_document_version WHERE version_id = 'dv_2'", String.class));
    }

    @Test
    void shouldNotResumeALostVersionThatIsStillQueuedHere() {
        document("doc_1", "INDEXED", "dv_1", LONG_AGO);
        version("dv_1", "doc_1", "ACTIVE");
        version("dv_2", "doc_1", "BUILDING");
        when(dispatcher.isInFlight("dv_2")).thenReturn(true);

        assertEquals(0, service.recover());

        verifyNoInteractions(pipeline);
    }

    @Test
    void shouldHandAnInterruptedCleanupBackToItsOwnRetryScan() {
        task("kb_deleted", "CLEANUP", "RUNNING", 0);
        task("kb_waiting", "CLEANUP", "PENDING", 0);

        assertEquals(0, service.recover());

        assertEquals("FAILED", taskColumn("kb_deleted", "status"));
        assertEquals("PENDING", taskColumn("kb_waiting", "status"));
    }

    private void document(String docId, String status, String currentVersionId, LocalDateTime updatedAt) {
        jdbc.update("INSERT INTO t_kb_document (doc_id, kb_id, process_status, current_version_id, updated_at) "
                + "VALUES (?, ?, ?, ?, ?)", docId, KB_ID, status, currentVersionId, updatedAt);
    }

    private void version(String versionId, String docId, String status) {
        jdbc.update("INSERT INTO t_kb_document_version (version_id, doc_id, status, updated_at) "
                + "VALUES (?, ?, ?, ?)", versionId, docId, status, LONG_AGO);
    }

    private void task(String bizId, String type, String status, int interruptions) {
        jdbc.update("INSERT INTO t_kb_task (task_id, biz_id, task_type, status, interrupted_count, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)", "task_" + bizId, bizId, type, status, interruptions, LONG_AGO);
    }

    private String taskColumn(String bizId, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM t_kb_task WHERE biz_id = ?", String.class, bizId);
    }
}
