package io.kbrag.infrastructure.connector;

import io.kbrag.common.exception.BizException;
import io.kbrag.domain.config.KbProperties;
import io.kbrag.domain.model.ExtSourceConfig;
import io.kbrag.domain.service.UrlGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证对象存储 endpoint 的地址约束；全部使用地址字面量，不发起任何网络请求。 */
class S3CompatibleConnectorTest {

    private final KbProperties properties = new KbProperties();
    private final S3CompatibleConnector connector = new S3CompatibleConnector(new UrlGuard(properties));

    @Test
    void shouldAcceptAnIntranetStoreByDefaultAndRefuseItOnceDisallowed() {
        assertThatCode(() -> connector.validateConfig(config("http://192.168.1.20:9000")))
                .doesNotThrowAnyException();

        properties.getExtSource().setAllowInternalAddress(false);

        assertThatThrownBy(() -> connector.validateConfig(config("http://192.168.1.20:9000")))
                .isInstanceOf(BizException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://169.254.169.254", "http://100.100.100.200", "100.100.100.200"})
    void shouldNeverReachAMetadataEndpoint(String endpoint) {
        assertThatThrownBy(() -> connector.validateConfig(config(endpoint))).isInstanceOf(BizException.class);
        // 升级前登记的数据源不会再走一次登记校验，建立连接时同样要拦住。
        assertThatThrownBy(() -> connector.listObjects(config(endpoint))).isInstanceOf(BizException.class);
        assertThat(connector.testConnection(config(endpoint)).isUp()).isFalse();
    }

    private ExtSourceConfig config(String endpoint) {
        return new ExtSourceConfig(endpoint, null, "bucket", null, "access", "secret", 10, 1000, 1024L);
    }
}
