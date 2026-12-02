package com.hub.backend.common.config;

import com.hub.backend.common.config.properties.LlmProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;

/**
 * Shared outbound HTTP client used by the {@code infra} adapters.
 *
 * <p>HTTP/1.1 is pinned on purpose: several OpenAI-compatible relays reject the
 * HTTP/2 upgrade or close the stream prematurely.</p>
 */
@Configuration
public class HttpClientConfig {

    private static final Logger log = LoggerFactory.getLogger(HttpClientConfig.class);

    @Bean
    @Primary
    public HttpClient llmHttpClient(LlmProperties properties) {
        return buildClient(properties, HttpClient.Redirect.NORMAL);
    }

    @Bean
    public HttpClient imageDownloadHttpClient(LlmProperties properties) {
        // 生图落库要拉上游临时 CDN。本机浏览器常走系统/软件代理，JVM 默认直连会 connect timeout，
        // 最终只剩不可持久化的直链（切页丢图、绘画模块看不到）。
        return buildClient(properties, HttpClient.Redirect.NEVER);
    }

    private static HttpClient buildClient(LlmProperties properties, HttpClient.Redirect redirects) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(redirects)
                .connectTimeout(properties.getConnectTimeout());
        ProxySelector proxy = resolveProxy(properties.getHttpsProxy());
        if (proxy != null) {
            builder.proxy(proxy);
        }
        return builder.build();
    }

    /**
     * 解析 {@code app.llm.https-proxy} / {@code HTTPS_PROXY} / {@code HTTP_PROXY}。
     * 例如 {@code http://127.0.0.1:7897}（Clash 等本地代理）。
     */
    static ProxySelector resolveProxy(String configured) {
        String raw = firstNonBlank(
                configured,
                System.getenv("HTTPS_PROXY"),
                System.getenv("https_proxy"),
                System.getenv("HTTP_PROXY"),
                System.getenv("http_proxy"));
        if (raw == null) {
            return null;
        }
        try {
            URI uri = URI.create(raw.contains("://") ? raw.strip() : "http://" + raw.strip());
            String host = uri.getHost();
            int port = uri.getPort() > 0 ? uri.getPort() : 80;
            if (host == null || host.isBlank()) {
                log.warn("Ignoring invalid LLM HTTPS proxy: {}", raw);
                return null;
            }
            log.info("LLM HTTP clients will use proxy {}:{}", host, port);
            return ProxySelector.of(new InetSocketAddress(host, port));
        } catch (IllegalArgumentException exception) {
            log.warn("Ignoring invalid LLM HTTPS proxy: {}", raw);
            return null;
        }
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.strip();
            }
        }
        return null;
    }
}
