package com.yizhaoqi.smartpai.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.client.resilience.ModelCallGuard;
import com.yizhaoqi.smartpai.client.resilience.ModelCallPriority;
import com.yizhaoqi.smartpai.client.resilience.ModelWebClientFactory;
import com.yizhaoqi.smartpai.config.ModelCallProperties;
import com.yizhaoqi.smartpai.service.ModelProviderConfigService;
import com.yizhaoqi.smartpai.service.RateLimitService;
import com.yizhaoqi.smartpai.service.UsageQuotaService;
import com.yizhaoqi.smartpai.utils.RequestDeadline;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

// 嵌入向量生成客户端
@Component
public class EmbeddingClient {

    public enum UsageType {
        UPLOAD,
        QUERY
    }

    @Value("${embedding.api.batch-size:100}")
    private int batchSize;

    @Value("${embedding.api.send-dimensions:#{null}}")
    private Boolean sendDimensions;

    private static final Logger logger = LoggerFactory.getLogger(EmbeddingClient.class);
    private final ObjectMapper objectMapper;
    private final RateLimitService rateLimitService;
    private final UsageQuotaService usageQuotaService;
    private final ModelProviderConfigService modelProviderConfigService;
    private final ModelWebClientFactory webClientFactory;
    private final ModelCallGuard modelCallGuard;
    private final ModelCallProperties modelCallProperties;

    public EmbeddingClient(ObjectMapper objectMapper,
                           RateLimitService rateLimitService,
                           UsageQuotaService usageQuotaService,
                           ModelProviderConfigService modelProviderConfigService,
                           ModelWebClientFactory webClientFactory,
                           ModelCallGuard modelCallGuard,
                           ModelCallProperties modelCallProperties) {
        this.objectMapper = objectMapper;
        this.rateLimitService = rateLimitService;
        this.usageQuotaService = usageQuotaService;
        this.modelProviderConfigService = modelProviderConfigService;
        this.webClientFactory = webClientFactory;
        this.modelCallGuard = modelCallGuard;
        this.modelCallProperties = modelCallProperties;
    }

    @PostConstruct
    public void init() {
        ModelProviderConfigService.ActiveProviderView provider = modelProviderConfigService.getActiveProvider(ModelProviderConfigService.SCOPE_EMBEDDING);
        logger.info("EmbeddingClient 初始化 - Provider: {}, 模型: {}, 批次大小: {}, 维度: {}, API地址: {}",
                provider.provider(), provider.model(), batchSize, provider.dimension(), provider.apiBaseUrl());
    }

    /**
     * 调用已选择的 OpenAI 兼容 embedding API 生成向量
     * @param texts 输入文本列表
     * @return 对应的向量列表
     */
    public List<float[]> embed(List<String> texts) {
        return embedWithUsage(texts, "system", UsageType.UPLOAD).vectors();
    }

    public List<float[]> embed(List<String> texts, String requesterId) {
        return embedWithUsage(texts, requesterId, UsageType.UPLOAD).vectors();
    }

    public List<float[]> embed(List<String> texts, String requesterId, UsageType usageType) {
        return embedWithUsage(texts, requesterId, usageType).vectors();
    }

    public EmbeddingUsageResult embedWithUsage(List<String> texts, String requesterId, UsageType usageType) {
        return embedWithProvider(texts, requesterId, usageType,
                modelProviderConfigService.getActiveProvider(ModelProviderConfigService.SCOPE_EMBEDDING));
    }

    /**
     * 使用指定 provider 生成向量。embedding 模型升级重建索引时，新索引要用目标模型生成，
     * 而线上查询仍用当前激活的模型，二者在切换别名之前必须并存。
     */
    public EmbeddingUsageResult embedWithProvider(List<String> texts,
                                                  String requesterId,
                                                  UsageType usageType,
                                                  ModelProviderConfigService.ActiveProviderView provider) {
        try {
            modelProviderConfigService.checkEmbeddingTarget(provider);
            String normalizedRequesterId = requesterId == null || requesterId.isBlank() ? "unknown" : requesterId;
            logger.info("开始生成向量，文本数量: {}", texts.size());

            List<float[]> all = new ArrayList<>(texts.size());
            int totalTokens = 0;
            for (int start = 0; start < texts.size(); start += batchSize) {
                int end = Math.min(start + batchSize, texts.size());
                List<String> sub = texts.subList(start, end);
                UsageQuotaService.TokenReservationBundle reservation = usageType == UsageType.QUERY
                        ? rateLimitService.reserveEmbeddingQueryUsage(normalizedRequesterId, sub)
                        : rateLimitService.reserveEmbeddingUploadUsage(normalizedRequesterId, sub);
                logger.debug("调用向量 API, 批次: {}-{} (size={})", start, end - 1, sub.size());
                try {
                    String response = callApi(sub, provider, usageType);
                    EmbeddingApiResponse parsedResponse = parseEmbeddingResponse(response, sub, provider.dimension());
                    usageQuotaService.settleReservation(reservation, parsedResponse.totalTokens());
                    all.addAll(parsedResponse.vectors());
                    totalTokens += parsedResponse.totalTokens();
                } catch (Exception e) {
                    usageQuotaService.abortReservation(reservation);
                    throw e;
                }
            }
            logger.info("成功生成向量，总数量: {}", all.size());
            return new EmbeddingUsageResult(all, totalTokens, modelVersionOf(provider));
        } catch (WebClientResponseException e) {
            // 不记录供应商回显的请求头、正文或原始材料。
            logger.error("向量 API 调用失败: HTTP {}", e.getStatusCode().value());
            throw new IllegalStateException("向量生成失败: HTTP " + e.getStatusCode().value());
        } catch (Exception e) {
            logger.error("调用向量化 API 失败: {} - 类型: {}",
                    e.getMessage(),
                    e.getClass().getSimpleName(), e);
            throw new RuntimeException("向量生成失败: " + e.getMessage(), e);
        }
    }

    /**
     * 重试、熔断、舱壁、QPS 限流都在 ModelCallGuard 里：网络错误、超时、429、5xx 按指数退避加抖动重试，
     * 429/503 带 Retry-After 时按服务端要求等待。embedding 不切换供应商，不同模型的向量不能混用
     */
    private String callApi(List<String> batch, ModelProviderConfigService.ActiveProviderView provider, UsageType usageType) {
        Map<String, Object> requestBody = EmbeddingProtocol.request(provider.model(), batch, provider.dimension(), sendDimensions);
        logger.debug("发送嵌入请求: provider={}, model={}, dimensions={}, batchSize={}",
                provider.provider(), provider.model(), provider.dimension(), batch.size());

        // 查询向量是在线问答链路，上传向量化是后台任务，QPS 紧张时让位
        ModelCallPriority priority = usageType == UsageType.QUERY ? ModelCallPriority.ONLINE : ModelCallPriority.BACKGROUND;
        // 问答请求里查询向量的单次超时和整体等待都不超过请求剩余时间（含重试）
        Duration attemptTimeout = RequestDeadline.cap(
                Duration.ofSeconds(Math.max(modelCallProperties.getTimeout().getEmbeddingSeconds(), 1L)));
        Mono<String> call = modelCallGuard.guardMono(
                ModelCallGuard.SCOPE_EMBEDDING,
                provider.provider(),
                priority,
                attemptTimeout,
                () -> webClientFactory.clientFor(ModelCallGuard.SCOPE_EMBEDDING, provider)
                        .post()
                        .uri("/embeddings")
                        .bodyValue(requestBody)
                        .retrieve()
                        .bodyToMono(String.class)
        );
        return RequestDeadline.remaining().map(call::block).orElseGet(call::block);
    }

    private EmbeddingApiResponse parseEmbeddingResponse(String response, List<String> inputTexts, Integer dimension) throws Exception {
        JsonNode jsonNode;
        try {
            jsonNode = objectMapper.readTree(response);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalidJson) {
            throw new IllegalArgumentException("Embedding 响应不是有效的 JSON");
        }
        List<float[]> vectors = EmbeddingProtocol.vectors(jsonNode, inputTexts.size(), dimension);
        JsonNode usage = jsonNode.path("usage");
        int totalTokens = usage.path("total_tokens").asInt(usage.path("input_tokens").asInt(0));
        return new EmbeddingApiResponse(vectors, totalTokens > 0 ? totalTokens : usageQuotaService.estimateEmbeddingTokens(inputTexts));
    }

    public String currentModelVersion() {
        return modelVersionOf(modelProviderConfigService.getActiveProvider(ModelProviderConfigService.SCOPE_EMBEDDING));
    }

    public static String modelVersionOf(ModelProviderConfigService.ActiveProviderView provider) {
        return provider.provider() + ":" + provider.model() + ":" + provider.dimension();
    }

    private record EmbeddingApiResponse(List<float[]> vectors, int totalTokens) {
    }

    public record EmbeddingUsageResult(List<float[]> vectors, int totalTokens, String modelVersion) {
    }
}
