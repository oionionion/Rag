package com.yizhaoqi.smartpai.client;

import com.yizhaoqi.smartpai.model.ModelProviderConfig;
import com.yizhaoqi.smartpai.repository.ModelProviderConfigRepository;
import com.yizhaoqi.smartpai.service.ModelProviderConfigService;
import com.yizhaoqi.smartpai.service.ModelProviderConfigService.ProviderConnectionTestRequest;
import com.yizhaoqi.smartpai.utils.SecretCryptoService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HostedProviderRoutingTest {
    private static final String BASE = "http://127.0.0.1:18081/v1";
    private final ModelProviderConfigRepository repo = mock(ModelProviderConfigRepository.class);
    private final ModelProviderConfigService service = new ModelProviderConfigService(repo, mock(SecretCryptoService.class));

    @BeforeEach void configure() {
        ReflectionTestUtils.setField(service, "hostedOnly", true);
        ReflectionTestUtils.setField(service, "hostedChatUrl", BASE + "/chat/completions");
        ReflectionTestUtils.setField(service, "hostedChatModel", "fixture-chat");
        ReflectionTestUtils.setField(service, "hostedChatKey", "fixture-chat-key");
        ReflectionTestUtils.setField(service, "hostedEmbeddingUrl", BASE + "/embeddings");
        ReflectionTestUtils.setField(service, "hostedEmbeddingModel", "fixture-embedding");
        ReflectionTestUtils.setField(service, "hostedEmbeddingDimension", 2);
        ReflectionTestUtils.setField(service, "hostedEmbeddingKey", "fixture-embedding-key");
        ReflectionTestUtils.setField(service, "embeddingApiUrl", "http://127.0.0.1:18082/v1");
        ReflectionTestUtils.setField(service, "embeddingModel", "legacy");
        ReflectionTestUtils.setField(service, "embeddingDimension", 4);
        ModelProviderConfig stale = new ModelProviderConfig();
        stale.setConfigScope("llm"); stale.setProviderCode("qwen"); stale.setActive(true); stale.setEnabled(true);
        stale.setApiBaseUrl("http://127.0.0.1:18082/v1"); stale.setModelName("legacy-chat");
        when(repo.findAll()).thenReturn(List.of(stale));
        service.reloadSettings();
    }

    @Test void chatIgnoresStaleActiveAndBackupProviders() {
        var active = service.getActiveProvider("llm");
        assertEquals(BASE, active.apiBaseUrl());
        assertEquals("fixture-chat", active.model());
        assertEquals("fixture-chat-key", active.apiKey());
        assertEquals(List.of(active), service.getLlmFailoverChain(List.of("qwen", "deepseek")));
        ReflectionTestUtils.setField(service, "hostedChatKey", "");
        assertThrows(IllegalStateException.class, () -> service.getActiveProvider("llm"));
    }

    @Test void embeddingIsAReindexTargetNotAnImplicitSpaceChange() {
        var active = service.getActiveProvider("embedding");
        assertEquals("aliyun:legacy:4", EmbeddingClient.modelVersionOf(active));
        assertThrows(IllegalStateException.class, () -> service.checkEmbeddingTarget(active));
        var staged = service.getProvider("embedding", "hosted");
        assertEquals(BASE, staged.apiBaseUrl());
        assertEquals("fixture-embedding-key", staged.apiKey());
        assertEquals("hosted:fixture-embedding:2", EmbeddingClient.modelVersionOf(staged));
        assertDoesNotThrow(() -> service.checkEmbeddingTarget(staged));
        ReflectionTestUtils.setField(service, "hostedEmbeddingModel", "different-same-dimension");
        assertThrows(IllegalStateException.class, () -> service.checkEmbeddingTarget(staged));
    }

    @Test void hostedProbeRejectsAnUnconfiguredDestinationEvenWithExplicitKey() {
        var result = service.testConnection("llm", new ProviderConnectionTestRequest("hosted",
                "http://127.0.0.1:18082/v1", "fixture-chat", "fixture-key", null));
        assertFalse(result.success());
        assertTrue(result.message().contains("托管"));
    }

    @Test void blankProbeKeyIsReusableOnlyAtItsConfiguredOrigin() throws Exception {
        var received = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            received.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(204, -1); exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var request = new ProviderConnectionTestRequest("deepseek", base+"/chat/completions", "fixture", "", null);
            ReflectionTestUtils.setField(service, "hostedOnly", false);
            ReflectionTestUtils.setField(service, "deepSeekApiUrl", base);
            ReflectionTestUtils.setField(service, "deepSeekApiKey", "fixture-legacy");
            service.reloadSettings();
            assertTrue(service.testConnection("llm", request).success());
            assertEquals("Bearer fixture-legacy", received.get());
            received.set(null);
            ReflectionTestUtils.setField(service, "deepSeekApiUrl", "https://fixture.invalid/v1");
            service.reloadSettings();
            assertFalse(service.testConnection("llm", request).success());
            assertNull(received.get());
        } finally { server.stop(0); }
    }

    @Test void aHigherPriorityBootstrapOverrideFailsStartupInsteadOfSendingSampleDocuments() {
        ReflectionTestUtils.setField(service, "knowledgeBootstrapEnabled", true);
        assertThrows(IllegalStateException.class, service::loadPersistedConfigs);
    }

    @Test void profileDisablesStartupAndOptionalCalls() throws Exception {
        var env = new MockEnvironment();
        var sources = new YamlPropertySourceLoader().load("hosted", new ClassPathResource("application-hosted-rocketmq.yml"));
        sources.forEach(source -> env.getPropertySources().addLast(source));
        for (String key : List.of("knowledge.bootstrap.enabled", "model-call.failover.llm-enabled",
                "knowledge.contextual-retrieval.enabled", "search.query-rewrite.enabled", "ai.citation-verification.enabled",
                "search.hybrid.rerank.enabled", "search.hybrid.rerank.reuse-dashscope-embedding-key")) {
            assertEquals(Boolean.FALSE, env.getProperty(key, Boolean.class), key);
        }
        assertEquals("flat", env.getProperty("search.hybrid.rerank.protocol"));
    }
}
