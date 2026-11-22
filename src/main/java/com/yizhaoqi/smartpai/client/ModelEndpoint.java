package com.yizhaoqi.smartpai.client;

import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import java.net.URI;

/** HTTP destinations only; credentials stay in headers, never in URLs or error messages. */
public final class ModelEndpoint {
    private ModelEndpoint() {}

    /** Never replay a POST (credentials or documents) at a Location supplied by the model server. */
    public static WebClient.Builder clientBuilder(HttpClient http) {
        return WebClient.builder().clientConnector(new ReactorClientHttpConnector(http.followRedirect(false)))
                .filter((request, next) -> next.exchange(request).flatMap(response -> response.statusCode().is3xxRedirection()
                        ? response.releaseBody().then(Mono.error(new IllegalStateException("拒绝模型端点重定向")))
                        : Mono.just(response)));
    }

    public static URI requireHttp(String url) {
        try {
            URI uri = URI.create(url.trim());
            if (("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawQuery() == null
                    && uri.getRawFragment() == null && uri.getPort() != 0 && uri.getPort() <= 65535) {
                return uri;
            }
        } catch (IllegalArgumentException | NullPointerException ignored) {
            // URI syntax exceptions can contain the unredacted input.
        }
        throw new IllegalArgumentException("模型地址必须为绝对 HTTP(S) 地址，不含用户信息、查询参数或片段");
    }

    public static boolean sameOrigin(String left, String right) {
        URI a = requireHttp(left), b = requireHttp(right);
        return a.getScheme().equalsIgnoreCase(b.getScheme()) && a.getHost().equalsIgnoreCase(b.getHost())
                && effectivePort(a) == effectivePort(b);
    }

    private static int effectivePort(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }
}
