package io.kbrag.infrastructure.web;

import io.kbrag.common.api.ErrorCode;
import io.kbrag.common.exception.BizException;
import io.kbrag.domain.config.KbProperties;
import io.kbrag.domain.model.FetchCredential;
import io.kbrag.domain.port.WebPageFetcher;
import io.kbrag.domain.service.UrlGuard;
import io.kbrag.domain.service.WebAuthException;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;

/**
 * Fetches web pages for URL import, the M12 contract section 3.3.
 *
 * <p><b>Redirects are followed by hand, never by the HTTP client.</b> An automatic follow would
 * request whatever Location the remote server names, which is exactly how a public URL that 302s to
 * {@code 169.254.169.254} defeats a guard that only checked the first address - so every hop goes
 * through {@link UrlGuard} again before a connection is opened to it.
 *
 * <p><b>The connection uses the addresses the guard approved.</b> {@link UrlGuard} doubles as the
 * client's DNS, so there is no second lookup in which an attacker controlled name could switch from
 * a public address to an internal one. That hook is why this class uses OkHttp and not the JDK client.
 *
 * <p>The body is read in bounded chunks against the size cap rather than trusting Content-Length:
 * a chunked response carries no length at all, and a hostile one may understate it.
 *
 * <p>This is the static half of the M17 fetcher pair: it ignores {@code renderJs} and always fetches
 * the server HTML. {@link WebPageFetcherDispatcher} routes render_js sources to the browser instead,
 * so this class is never asked to render.
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@Component
public class HttpWebPageFetcher implements WebPageFetcher {

    private static final int BYTES_PER_MB = 1024 * 1024;
    private static final int COPY_BUFFER_SIZE = 8192;
    private static final int HTTP_UNAUTHORIZED = 401;
    private static final String HEADER_LOCATION = "Location";
    private static final String HEADER_CONTENT_TYPE = "Content-Type";
    private static final String USER_AGENT = "kb-rag/1.0 (+url-import)";

    /** Content type (parameters stripped, lower case) to the extension the upload chain expects. */
    private static final Map<String, String> EXTENSION_BY_CONTENT_TYPE = Map.of(
            "text/html", "html",
            "application/xhtml+xml", "html",
            "text/plain", "txt",
            "text/markdown", "md");

    /** Extension assumed when the response carries no Content-Type header at all. */
    private static final String DEFAULT_EXTENSION = "html";

    private final UrlGuard urlGuard;
    private final KbProperties properties;
    private final OkHttpClient httpClient;

    public HttpWebPageFetcher(UrlGuard urlGuard, KbProperties properties) {
        this.urlGuard = urlGuard;
        this.properties = properties;
        Duration timeout = Duration.ofMillis(properties.getWebImport().getFetchTimeoutMs());
        this.httpClient = new OkHttpClient.Builder()
                // Never following on its own is the whole point: see the class comment on redirects.
                .followRedirects(false)
                .followSslRedirects(false)
                .dns(urlGuard::resolveAllowed)
                .connectTimeout(timeout)
                .readTimeout(timeout)
                .build();
    }

    @Override
    public FetchedPage fetch(FetchRequest request) {
        // renderJs is handled by the dispatcher, which never routes a render_js source here; the
        // static path fetches the server HTML as is regardless of the flag.
        String current = request.url();
        int maxRedirects = Math.max(0, properties.getWebImport().getMaxRedirects());
        for (int hop = 0; hop <= maxRedirects; hop++) {
            URI uri = urlGuard.validate(current);
            try (Response response = send(uri, request.credential())) {
                int status = response.code();
                if (isRedirect(status)) {
                    // The credential is not carried over explicitly: the next hop re-enters this loop
                    // and the host check in send() decides afresh - a redirect onto a foreign host
                    // therefore drops the header instead of walking it out of the site.
                    current = redirectTarget(uri, response);
                    continue;
                }
                if (status == HTTP_UNAUTHORIZED) {
                    // A dedicated type, because the sync pass stops fetching the same host after one of
                    // these: sites like Confluence CAPTCHA-lock an account after a few failures.
                    throw new WebAuthException("站点认证被拒绝（HTTP 401），请检查该 host 的凭据");
                }
                if (!response.isSuccessful()) {
                    throw new BizException(ErrorCode.INTERNAL_ERROR, "页面返回状态码 " + status + "，抓取失败");
                }
                String extension = extensionOf(response);
                return new FetchedPage(readBounded(response.body().byteStream()), extension, uri.toString());
            }
        }
        throw new BizException(ErrorCode.INTERNAL_ERROR,
                "重定向超过 " + maxRedirects + " 次，抓取中止");
    }

    private Response send(URI uri, FetchCredential credential) {
        try {
            Request.Builder builder = new Request.Builder()
                    .url(uri.toString())
                    .header("Accept", "text/html, text/plain, text/markdown, application/xhtml+xml")
                    .header("User-Agent", USER_AGENT);
            // Exact host match, decided per hop: the header goes to the credential's site and nowhere
            // else, no matter where a redirect chain wanders.
            if (credential != null && credential.appliesTo(uri)) {
                builder.header(credential.headerName(), credential.headerValue());
            }
            return httpClient.newCall(builder.build()).execute();
        } catch (IllegalArgumentException e) {
            throw new BizException(ErrorCode.INVALID_PARAM, "URL 或凭据格式不正确", e);
        } catch (IOException e) {
            log.info("web page fetch failed, uri={}, error={}", uri, e.getMessage());
            throw new BizException(ErrorCode.INTERNAL_ERROR, "页面抓取失败：" + e.getMessage(), e);
        }
    }

    private boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private String redirectTarget(URI from, Response response) {
        String location = response.header(HEADER_LOCATION);
        if (location == null || location.isBlank()) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "页面返回重定向但缺少目标地址");
        }
        // A relative Location is legal per RFC 7231 and resolves against the hop that issued it.
        return from.resolve(location.trim()).toString();
    }

    /**
     * Maps the response content type onto the file extension the upload chain validates against.
     * Anything outside the text whitelist is rejected: a PDF or an image behind a URL belongs to the
     * file upload path where the magic number checks live.
     */
    private String extensionOf(Response response) {
        String header = response.header(HEADER_CONTENT_TYPE);
        if (header == null || header.isBlank()) {
            return DEFAULT_EXTENSION;
        }
        String mediaType = header.split(";")[0].trim().toLowerCase(Locale.ROOT);
        if (mediaType.isEmpty()) {
            return DEFAULT_EXTENSION;
        }
        String extension = EXTENSION_BY_CONTENT_TYPE.get(mediaType);
        if (extension == null) {
            throw BizException.invalidParam("仅支持网页与文本类内容，该地址返回 " + mediaType);
        }
        return extension;
    }

    private byte[] readBounded(InputStream body) {
        long maxBytes = (long) properties.getWebImport().getMaxPageSizeMb() * BYTES_PER_MB;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[COPY_BUFFER_SIZE];
        try (InputStream in = body) {
            int read;
            while ((read = in.read(chunk)) != -1) {
                if (buffer.size() + read > maxBytes) {
                    throw BizException.invalidParam("页面超过 "
                            + properties.getWebImport().getMaxPageSizeMb() + " MB 上限，抓取中止");
                }
                buffer.write(chunk, 0, read);
            }
        } catch (IOException e) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "读取页面内容失败：" + e.getMessage(), e);
        }
        return buffer.toByteArray();
    }
}
