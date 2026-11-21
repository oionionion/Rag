package com.yizhaoqi.smartpai.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.config.HybridSearchProperties;
import com.yizhaoqi.smartpai.service.ModelProviderConfigService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RerankClientTest {

    private final ModelProviderConfigService providerConfig = mock(ModelProviderConfigService.class);
    private final HybridSearchProperties properties = new HybridSearchProperties();
    private final RerankClient client = new RerankClient(properties, providerConfig, new ObjectMapper());

    @Test
    void parsesCompleteDashScopeResponseInScoreOrder() {
        String response = """
                {"output":{"results":[
                  {"index":1,"relevance_score":0.31},
                  {"index":0,"relevance_score":0.92},
                  {"index":2,"relevance_score":0.0}
                ]},"usage":{"total_tokens":120},"request_id":"r1"}
                """;

        List<RerankClient.RerankHit> hits = client.parseResponse(response, 3);

        assertEquals(List.of(new RerankClient.RerankHit(0, 0.92), new RerankClient.RerankHit(1, 0.31),
                new RerankClient.RerankHit(2, 0.0)), hits);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[]",
            "[{\"index\":0,\"relevance_score\":0.9}]",
            "[{\"index\":0,\"relevance_score\":0.9},{\"index\":0,\"relevance_score\":0.8}]",
            "[{\"index\":0,\"relevance_score\":0.9},{\"index\":2,\"relevance_score\":0.8}]",
            "[{\"index\":0,\"relevance_score\":0.9},{\"index\":1.5,\"relevance_score\":0.8}]",
            "[{\"index\":0,\"relevance_score\":0.9},{\"index\":1}]",
            "[{\"index\":0,\"relevance_score\":0.9},{\"index\":1,\"relevance_score\":\"0.8\"}]",
            "[{\"index\":0,\"relevance_score\":0.9},{\"index\":1,\"relevance_score\":1.2}]"
    })
    void rejectsIncompleteOrInvalidResults(String results) {
        String response = "{\"output\":{\"results\":" + results + "}}";

        assertThrows(IllegalStateException.class, () -> client.parseResponse(response, 2));
    }

    @Test
    void failsOnUnexpectedResponse() {
        assertThrows(IllegalStateException.class, () -> client.parseResponse("{\"code\":\"InvalidApiKey\"}", 2));
        assertThrows(IllegalStateException.class, () -> client.parseResponse("not json", 2));
    }

    @Test
    void requiresApiKeyWhenEmbeddingProviderIsNotDashScope() {
        when(providerConfig.getActiveProvider(ModelProviderConfigService.SCOPE_EMBEDDING)).thenReturn(
                new ModelProviderConfigService.ActiveProviderView("zhipu", "智谱", "openai-compatible", "https://x", "embedding-3", "k", 2048));

        assertThrows(IllegalStateException.class, () -> client.rerank("q", List.of("doc")));
    }

    @Test
    void emptyCandidatesSkipTheCall() {
        assertEquals(List.of(), client.rerank("q", List.of()));
    }
}
