package io.kbrag.domain.service;

import io.kbrag.common.exception.BizException;
import io.kbrag.domain.config.KbProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Covers the SSRF gate of the M12 contract: URL import is the first outbound request built from
 * user input, so everything that could reach loopback, RFC1918, link local (the cloud metadata
 * endpoint lives there) or a smuggled credential has to be refused before a socket opens.
 *
 * <p>Every internal case uses an address literal, so no test depends on a resolver being online.
 *
 * @author owlzhangfq@gmail.com
 */
class UrlGuardTest {

    private final KbProperties properties = new KbProperties();
    private final UrlGuard guard = new UrlGuard(properties);

    @Test
    void shouldAcceptAPublicHttpUrl() {
        // A public address literal: accepted without any DNS round trip.
        URI uri = guard.validate("http://93.184.216.34/docs/guide");

        assertEquals("93.184.216.34", uri.getHost());
    }

    @Test
    void shouldRejectABlankUrl() {
        assertThrows(BizException.class, () -> guard.validate("   "));
        assertThrows(BizException.class, () -> guard.validate(null));
    }

    @Test
    void shouldRejectAMalformedUrl() {
        assertThrows(BizException.class, () -> guard.validate("http://exa mple.com/"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://93.184.216.34/file", "file:///etc/passwd", "gopher://93.184.216.34/"})
    void shouldRejectAnyNonHttpScheme(String url) {
        assertThrows(BizException.class, () -> guard.validate(url));
    }

    @Test
    void shouldRejectCredentialsInsideTheUrl() {
        // "http://internal@evil/" style smuggling: the userinfo part is refused outright.
        assertThrows(BizException.class, () -> guard.validate("http://admin:secret@93.184.216.34/"));
    }

    @Test
    void shouldRejectAUrlWithoutAHost() {
        assertThrows(BizException.class, () -> guard.validate("http:///path-only"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // Loopback, IPv4 and IPv6.
            "http://127.0.0.1/", "http://localhost/", "http://[::1]/",
            // RFC1918 private ranges.
            "http://10.0.0.1/", "http://172.16.0.1/", "http://192.168.1.1/",
            // Link local, which is where 169.254.169.254 - the metadata endpoint - lives.
            "http://169.254.169.254/latest/meta-data/",
            // Wildcard.
            "http://0.0.0.0/", "http://0.1.2.3/",
            // JDK 自带判断没有覆盖的内网段：运营商级 NAT、基准测试网段、保留地址、IPv6 唯一本地地址。
            "http://100.64.0.1/", "http://100.127.255.254/", "http://198.19.0.1/", "http://255.255.255.255/",
            "http://[fc00::1]/", "http://[fdff::1]/",
            // 把内网 IPv4 藏在 IPv6 里：NAT64、6to4、IPv4 兼容与映射地址。
            "http://[64:ff9b::7f00:1]/", "http://[2002:a00:1::]/", "http://[::a00:1]/", "http://[::ffff:10.0.0.1]/"})
    void shouldRejectEveryInternalAddress(String url) {
        assertThrows(BizException.class, () -> guard.validate(url));
    }

    @Test
    void shouldAdmitAnInternalAddressWhenTheSwitchDisarmsTheGuard() {
        // The development escape hatch: with the switch on, loopback is admitted - while a smuggled
        // credential is still refused, because the switch disarms only the address rejection.
        properties.getWebImport().setAllowInternalAddress(true);

        assertEquals("127.0.0.1", guard.validate("http://127.0.0.1/page").getHost());
        assertThrows(BizException.class, () -> guard.validate("http://admin:secret@127.0.0.1/"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://100.63.255.255/", "http://100.128.0.1/", "http://198.20.0.1/",
            "http://[2606:4700::1111]/", "http://[64:ff9b::5db8:d822]/"})
    void shouldAcceptPublicAddressesNextToTheInternalRanges(String url) {
        // 纯 IPv6 网络访问公网 IPv4 站点得到的就是 NAT64 地址，不能连它一起拒绝。
        assertEquals(url, guard.validate(url).toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"169.254.169.254", "100.100.100.200", "fd00:ec2::254"})
    void shouldRefuseTheMetadataEndpointEvenWhenInternalAddressesAreAllowed(String address) {
        properties.getWebImport().setAllowInternalAddress(true);
        properties.getExtSource().setAllowInternalAddress(true);

        assertThrows(BizException.class, () -> guard.resolveAllowed(address));
        assertThrows(BizException.class, () -> guard.resolveAllowedForExtSource(address));
    }

    @Test
    void shouldGovernExternalSourcesByTheirOwnSwitch() {
        // 自建 MinIO 通常在内网，默认放行；网页导入的开关与它互不影响。
        assertEquals(1, guard.resolveAllowedForExtSource("10.0.0.8").size());
        assertThrows(BizException.class, () -> guard.resolveAllowed("10.0.0.8"));

        properties.getExtSource().setAllowInternalAddress(false);
        assertThrows(BizException.class, () -> guard.resolveAllowedForExtSource("10.0.0.8"));
    }
}
