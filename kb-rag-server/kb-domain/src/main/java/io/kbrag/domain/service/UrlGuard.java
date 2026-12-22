package io.kbrag.domain.service;

import io.kbrag.common.exception.BizException;
import io.kbrag.domain.config.KbProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The SSRF gate of URL import, the M12 contract section 3.2.
 *
 * <p>URL import is the first place in the system where an outbound request goes to an address a
 * user typed rather than one an operator configured, so this guard is what keeps "index this page"
 * from becoming "read the cloud metadata endpoint". Every address the host resolves to has to be
 * public: a name with one public and one private A record is exactly the classic bypass.
 *
 * <p>The fetcher re-runs the guard on every redirect hop and on every sync (the registration may be
 * days old and DNS may have moved), which is why validation lives in a stateless domain service
 * both kb-app and the kb-infrastructure fetcher can share.
 *
 * <p>{@code kb.web-import.allow-internal-address} disarms only the internal-address rejection, for
 * development and intranet deployments; the scheme, credential, host and cloud metadata checks
 * always stand.
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@Component
public class UrlGuard {

    private static final Set<String> ALLOWED_SCHEMES = Set.of("http", "https");

    private final KbProperties properties;

    public UrlGuard(KbProperties properties) {
        this.properties = properties;
    }

    /**
     * Validates one outbound URL, rejecting anything that could reach an internal address.
     *
     * @param url address as the user or a redirect supplied it
     * @return parsed URI, ready for the fetcher
     */
    public URI validate(String url) {
        if (url == null || url.isBlank()) {
            throw BizException.invalidParam("URL 不能为空");
        }
        URI uri = parse(url.trim());
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!ALLOWED_SCHEMES.contains(scheme)) {
            throw BizException.invalidParam("仅支持 http/https 地址");
        }
        // Credentials in a URL are a smuggling vector ("http://internal@evil/") and no legitimate
        // public page needs them; anonymous fetch is a scope decision of the contract.
        if (uri.getUserInfo() != null) {
            throw BizException.invalidParam("URL 不能携带用户名密码");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw BizException.invalidParam("URL 缺少主机名");
        }
        resolveAllowed(host);
        return uri;
    }

    /**
     * 解析主机名，并保证返回的每个地址都允许访问。
     *
     * <p>供抓取器作为连接时的 DNS 实现：连接使用的正是这里校验过的地址。如果校验和连接各自解析一次，
     * 攻击者控制的域名可以在两次之间从公网地址切换到内网地址。
     *
     * @param host 主机名或地址字面量
     * @return 已通过校验的全部地址
     */
    public List<InetAddress> resolveAllowed(String host) {
        return resolveAllowed(host, properties.getWebImport().isAllowInternalAddress());
    }

    /**
     * 解析外部数据源的主机名，内网地址是否放行由 {@code kb.ext-source.allow-internal-address} 决定。
     *
     * @param host 主机名或地址字面量
     * @return 已通过校验的全部地址
     */
    public List<InetAddress> resolveAllowedForExtSource(String host) {
        return resolveAllowed(host, properties.getExtSource().isAllowInternalAddress());
    }

    private List<InetAddress> resolveAllowed(String host, boolean internalAllowed) {
        List<InetAddress> addresses = List.of(resolve(host));
        for (InetAddress address : addresses) {
            if (InternalAddressRanges.isCloudMetadata(address)) {
                // 元数据端点会直接吐出云凭据，没有任何合法内容，因此开关也不能放行。
                log.info("cloud metadata address rejected, host={}, address={}", host, address.getHostAddress());
                throw BizException.invalidParam("该地址指向云元数据服务，禁止访问");
            }
            if (!InternalAddressRanges.isInternal(address)) {
                continue;
            }
            if (!internalAllowed) {
                log.info("url rejected by ssrf guard, host={}, address={}", host, address.getHostAddress());
                throw BizException.invalidParam("该地址指向内网或本机，禁止抓取");
            }
            // Explicitly admitted by configuration; logged so an audit can see exactly which internal
            // addresses were reached under the relaxed policy.
            log.info("internal address admitted by configuration, host={}, address={}",
                    host, address.getHostAddress());
        }
        return addresses;
    }

    private URI parse(String url) {
        try {
            return URI.create(url);
        } catch (IllegalArgumentException e) {
            throw BizException.invalidParam("URL 格式不正确");
        }
    }

    private InetAddress[] resolve(String host) {
        try {
            return InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw BizException.invalidParam("无法解析该域名");
        }
    }
}
