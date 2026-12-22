package io.kbrag.app.security;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import io.kbrag.domain.config.KbProperties;
import io.kbrag.domain.mapper.ExtSourceMapper;
import io.kbrag.domain.mapper.WebCredentialMapper;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Base64;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 用真实 SQL 验证只有历史明文被加密，已加密的不会被再加密一层。 */
class CredentialEncryptionBackfillTest {

    @Test
    void shouldEncryptEveryPlaintextOnceAndKeepExistingCiphertext() {
        KbProperties properties = new KbProperties();
        properties.getSecurity().setCredentialEncryptionKey(Base64.getEncoder().encodeToString(new byte[32]));
        CredentialCipher cipher = new CredentialCipher(properties);
        var source = new DriverManagerDataSource(
                "jdbc:h2:mem:credentials_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(source);
        String audit = "created_at DATETIME, updated_at DATETIME, lock_version INT DEFAULT 0, deleted TINYINT DEFAULT 0";
        jdbc.execute("CREATE TABLE t_kb_ext_source (id BIGINT PRIMARY KEY, source_id VARCHAR(64), kb_id VARCHAR(64), "
                + "source_type VARCHAR(32), name VARCHAR(64), endpoint VARCHAR(64), region VARCHAR(64), "
                + "bucket VARCHAR(64), prefix VARCHAR(64), access_key VARCHAR(64), secret_key VARCHAR(2048), "
                + "sync_enabled INT, last_sync_at DATETIME, last_success_at DATETIME, "
                + "last_content_change_at DATETIME, last_sync_status VARCHAR(32), last_error VARCHAR(64), " + audit + ")");
        jdbc.execute("CREATE TABLE t_kb_web_credential (id BIGINT PRIMARY KEY, credential_id VARCHAR(64), "
                + "tenant_id VARCHAR(64), host VARCHAR(64), auth_type VARCHAR(16), username VARCHAR(64), "
                + "secret VARCHAR(2048), header_name VARCHAR(64), enabled INT, " + audit + ")");
        String existing = cipher.encrypt("already");
        jdbc.update("INSERT INTO t_kb_ext_source (id, secret_key) VALUES (1, 'plain'), (2, ?)", existing);
        jdbc.update("INSERT INTO t_kb_web_credential (id, secret) VALUES (1, 'password')");
        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setEnvironment(new Environment("test", new JdbcTransactionFactory(), source));
        configuration.addMapper(ExtSourceMapper.class);
        configuration.addMapper(WebCredentialMapper.class);

        try (var session = new MybatisSqlSessionFactoryBuilder().build(configuration).openSession(true)) {
            new CredentialEncryptionBackfill(cipher, session.getMapper(ExtSourceMapper.class),
                    session.getMapper(WebCredentialMapper.class)).run();
        }

        String migrated = jdbc.queryForObject("SELECT secret_key FROM t_kb_ext_source WHERE id = 1", String.class);
        assertTrue(migrated.startsWith(CredentialCipher.PREFIX));
        assertEquals("plain", cipher.decrypt(migrated));
        assertEquals(existing,
                jdbc.queryForObject("SELECT secret_key FROM t_kb_ext_source WHERE id = 2", String.class));
        assertEquals("password", cipher.decrypt(
                jdbc.queryForObject("SELECT secret FROM t_kb_web_credential WHERE id = 1", String.class)));
    }
}
