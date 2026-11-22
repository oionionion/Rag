package com.yizhaoqi.smartpai.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.config.HybridSearchProperties;
import com.yizhaoqi.smartpai.service.ModelProviderConfigService;
import com.yizhaoqi.smartpai.utils.RequestDeadline;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 百炼 / DashScope 文本排序（rerank）客户端。
 * 把问题和每个候选片段拼在一起计算相关性，比向量检索准但更慢，只用于融合后的几十条候选。
 */
@Component
public class RerankClient {

    private static final Logger logger = LoggerFactory.getLogger(RerankClient.class);
    private static final String DASHSCOPE_PROVIDER = "aliyun";

    private final HybridSearchProperties properties;
    private final ModelProviderConfigService modelProviderConfigService;
    private final ObjectMapper objectMapper;

    public RerankClient(HybridSearchProperties properties,
                        ModelProviderConfigService modelProviderConfigService,
                        ObjectMapper objectMapper) {
        this.properties = properties;
        this.modelProviderConfigService = modelProviderConfigService;
        this.objectMapper = objectMapper;
    }

    /**
     * @return 按相关性降序排列的结果，index 对应 documents 的下标
     */
    public List<RerankHit> rerank(String query, List<String> documents) {
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        HybridSearchProperties.Rerank cfg = properties.getRerank();
        boolean flat = "flat".equals(cfg.getProtocol());
        if (!flat && !"dashscope".equals(cfg.getProtocol())) throw new IllegalArgumentException("Unknown rerank protocol");
        if (cfg.getModel() == null || cfg.getModel().isBlank()) throw new IllegalStateException("未配置 rerank 模型");
        var endpoint = ModelEndpoint.requireHttp(cfg.getUrl());
        String apiKey = resolveApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("未配置可用于此地址的 rerank API Key（search.hybrid.rerank.api-key）");
        }

        Map<String, Object> body = flat ? Map.of("model", cfg.getModel(), "query", query, "documents", documents, "top_n", documents.size()) : Map.of(
                "model", cfg.getModel(),
                "input", Map.of("query", query, "documents", documents),
                "parameters", Map.of("return_documents", false, "top_n", documents.size())
        );

        long start = System.currentTimeMillis();
        String response = ModelEndpoint.clientBuilder(HttpClient.create())
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(4 * 1024 * 1024))
                .build()
                .post()
                .uri(endpoint)
                .bodyValue(body)
                .retrieve()
                .bodyToMono(String.class)
                .block(RequestDeadline.cap(Duration.ofSeconds(cfg.getTimeoutSeconds())));

        List<RerankHit> hits = parseResponse(response, documents.size());
        logger.debug("rerank 完成: model={}, candidates={}, costMs={}", cfg.getModel(), documents.size(),
                System.currentTimeMillis() - start);
        return hits;
    }

    List<RerankHit> parseResponse(String response, int documentCount) {
        try {
            JsonNode root = objectMapper.readTree(response);
            JsonNode results = ("flat".equals(properties.getRerank().getProtocol()) ? root : root.path("output")).path("results");
            if (!results.isArray()) {
                throw new IllegalStateException("rerank 响应缺少当前协议要求的 results 数组");
            }
            // top_n 等于候选数，每个候选都应有一个分数。缺少分数时由上层按 RRF 降级。
            if (results.size() != documentCount) {
                throw new IllegalStateException("rerank 结果数与候选数不符: expected="
                        + documentCount + ", actual=" + results.size());
            }
            boolean[] seen = new boolean[documentCount];
            List<RerankHit> hits = new ArrayList<>(documentCount);
            for (JsonNode item : results) {
                JsonNode indexNode = item.path("index");
                if (!indexNode.isIntegralNumber() || !indexNode.canConvertToInt()) {
                    throw new IllegalStateException("rerank 响应包含无效索引");
                }
                int index = indexNode.intValue();
                if (index < 0 || index >= documentCount || seen[index]) {
                    throw new IllegalStateException("rerank 响应包含越界或重复索引: " + index);
                }
                JsonNode scoreNode = item.path("relevance_score");
                double score = scoreNode.doubleValue();
                if (!scoreNode.isNumber() || !Double.isFinite(score) || score < 0 || score > 1) {
                    throw new IllegalStateException("rerank 响应包含无效分数: index=" + index);
                }
                seen[index] = true;
                hits.add(new RerankHit(index, score));
            }
            hits.sort(Comparator.comparingDouble(RerankHit::score).reversed());
            return List.copyOf(hits);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("rerank 响应不是有效的 JSON");
        }
    }

    String resolveApiKey() {
        String configured = properties.getRerank().getApiKey();
        if (configured != null && !configured.isBlank()) {
            return configured;
        }
        String official = "https://dashscope.aliyuncs.com";
        if (!properties.getRerank().isReuseDashscopeEmbeddingKey() || !"dashscope".equals(properties.getRerank().getProtocol())
                || !ModelEndpoint.sameOrigin(official, properties.getRerank().getUrl())) return null;
        var embedding = modelProviderConfigService.getActiveProvider(ModelProviderConfigService.SCOPE_EMBEDDING);
        return DASHSCOPE_PROVIDER.equals(embedding.provider()) && ModelEndpoint.sameOrigin(official, embedding.apiBaseUrl())
                ? embedding.apiKey() : null;
    }

    public record RerankHit(int index, double score) {
    }
}
