package io.kbrag.app.memory;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import io.kbrag.domain.mapper.MemoryNodeMapper;
import io.kbrag.domain.port.MemoryStore;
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
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 用真实 SQL 验证翻页与软删，mock 的 mapper 会对任何查询条件都返回同一批。 */
class MemoryRetentionServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 1, 0, 0);

    private final MemoryStore store = mock(MemoryStore.class);
    private JdbcTemplate jdbc;
    private SqlSession session;
    private MemoryRetentionService service;

    @BeforeEach
    void setUp() {
        var source = new DriverManagerDataSource(
                "jdbc:h2:mem:memory_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE t_kb_memory_node (id BIGINT PRIMARY KEY, node_id VARCHAR(512), library_id VARCHAR(512), rule_id VARCHAR(512), user_id VARCHAR(512), content VARCHAR(512), source VARCHAR(512), meta_data VARCHAR(512), expire_at DATETIME, "
                + ""
                + "created_at DATETIME, updated_at DATETIME, lock_version INT DEFAULT 0, deleted TINYINT DEFAULT 0)");
        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setEnvironment(new Environment("test", new JdbcTransactionFactory(), source));
        GlobalConfigUtils.setGlobalConfig(configuration,
                new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig()));
        configuration.addMapper(MemoryNodeMapper.class);
        session = new MybatisSqlSessionFactoryBuilder().build(configuration).openSession(true);
        service = new MemoryRetentionService(session.getMapper(MemoryNodeMapper.class), store);
    }

    @AfterEach
    void tearDown() {
        session.close();
        jdbc.execute("SHUTDOWN");
    }

    @Test
    void shouldRemoveEveryExpiredNodeInOneRunAndKeepTheRest() {
        for (int i = 1; i <= 450; i++) {
            node(i, NOW.minusDays(1));
        }
        node(1000, NOW.plusDays(1));
        node(1001, null);

        assertEquals(450, service.cleanupExpired(NOW));

        assertEquals(2, alive());
        verify(store, never()).delete("node_1000");
        verify(store, never()).delete("node_1001");
    }

    @Test
    void shouldKeepTheRowForTheNextRunWhenTheEngineDeleteFails() {
        node(1, NOW.minusDays(1));
        node(2, NOW.minusDays(1));
        doThrow(new IllegalStateException("engine down")).when(store).delete("node_1");

        assertEquals(1, service.cleanupExpired(NOW));
        assertEquals(1, alive());

        doNothing().when(store).delete(anyString());
        assertEquals(1, service.cleanupExpired(NOW));
        assertEquals(0, alive());
    }

    private void node(long id, LocalDateTime expireAt) {
        jdbc.update("INSERT INTO t_kb_memory_node (id, node_id, expire_at) VALUES (?, ?, ?)",
                id, "node_" + id, expireAt);
    }

    private int alive() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM t_kb_memory_node WHERE deleted = 0", Integer.class);
    }
}
