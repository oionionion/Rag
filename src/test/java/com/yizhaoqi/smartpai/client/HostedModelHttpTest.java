package com.yizhaoqi.smartpai.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.yizhaoqi.smartpai.client.resilience.*;
import com.yizhaoqi.smartpai.config.*;
import com.yizhaoqi.smartpai.service.*;
import com.yizhaoqi.smartpai.service.parse.HostedPdfOcr;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HostedModelHttpTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<String> body = new AtomicReference<>();
    private final AtomicReference<String> auth = new AtomicReference<>();
    private HttpServer server;
    @BeforeEach void start() throws Exception { server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0); server.start(); }
    @AfterEach void stop() { server.stop(0); }
    private String base() { return "http://127.0.0.1:"+server.getAddress().getPort()+"/v1"; }
    private void serve(String path, String response) {
        server.createContext("/v1"+path, exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] data=response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200,data.length); exchange.getResponseBody().write(data); exchange.close();
        });
    }
    @Test void scannedPageUsesConfiguredEndpointAndOneModel() throws Exception {
        serve("/chat/completions","{\"choices\":[{\"message\":{\"content\":\"Version A: 30 seconds\"}}]}");
        byte[] fixture;
        // Image-only PDF, no native text layer. Use visible pixels rather than relying on OCR for a blank page.
        BufferedImage scan = new BufferedImage(420, 80, BufferedImage.TYPE_INT_RGB);
        var ink = scan.createGraphics();
        try {
            ink.setColor(Color.WHITE); ink.fillRect(0, 0, scan.getWidth(), scan.getHeight());
            ink.setColor(Color.BLACK); ink.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 30));
            ink.drawString("Version A: 30 seconds", 12, 48);
        } finally { ink.dispose(); }
        try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
            var page = new PDPage(new PDRectangle(scan.getWidth(), scan.getHeight()));
            doc.addPage(page);
            try (var content = new PDPageContentStream(doc, page)) {
                content.drawImage(LosslessFactory.createFromImage(doc, scan), 0, 0, scan.getWidth(), scan.getHeight());
            }
            doc.save(out); fixture = out.toByteArray();
        }
        var client=new HostedPdfOcr(base()+"/chat/completions","test","fixture-ocr",2,false,json);
        assertEquals(List.of(new HostedPdfOcr.Page(1,"Version A: 30 seconds")),client.read(new ByteArrayInputStream(fixture)));
        var sent=json.readTree(body.get()); assertEquals("fixture-ocr",sent.path("model").asText());
        assertTrue(sent.at("/messages/0/content/0/image_url/url").asText().startsWith("data:image/png;base64,"));
        assertEquals("Bearer test",auth.get());
    }
    @Test void blankPageDoesNotCallOcr() throws Exception {
        serve("/chat/completions", "{}");
        var client = new HostedPdfOcr(base()+"/chat/completions", "fixture", "fixture-ocr", 2, false, json);
        try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
            doc.addPage(new PDPage()); doc.save(out);
            assertThrows(IOException.class, () -> client.read(new ByteArrayInputStream(out.toByteArray())));
            assertNull(body.get(), "Blank pages must not be posted to the OCR endpoint");
        }
    }
    @Test void embeddingsHonorDimensionsAndRejectWrongLength() throws Exception {
        serve("/embeddings","{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2]}],\"usage\":{\"total_tokens\":4}}");
        var cfg=new ModelCallProperties(); var factory=new ModelWebClientFactory(cfg);
        try {
            var client=new EmbeddingClient(json,mock(RateLimitService.class),mock(UsageQuotaService.class),mock(ModelProviderConfigService.class),factory,
                new ModelCallGuard(cfg,mock(ModelCallRateLimiter.class)),cfg);
            ReflectionTestUtils.setField(client,"batchSize",10);
            var provider=new ModelProviderConfigService.ActiveProviderView("fixture","fixture","openai",base(),"resizable","test",2);
            assertEquals(4,client.embedWithProvider(List.of("hello"),"fixture",EmbeddingClient.UsageType.UPLOAD,provider).totalTokens());
            var sent = json.readTree(body.get());
            assertEquals("resizable", sent.path("model").asText());
            assertEquals("hello", sent.at("/input/0").asText());
            assertEquals("float", sent.path("encoding_format").asText());
            assertEquals("Bearer test", auth.get());
            assertEquals(2,sent.path("dimensions").asInt()); assertFalse(json.readTree(body.get()).has("dimension"));
            var wrong=new ModelProviderConfigService.ActiveProviderView("fixture","fixture","openai",base(),"BAAI/bge-m3","test",1024);
            assertThrows(RuntimeException.class,()->client.embedWithProvider(List.of("hello"),"fixture",EmbeddingClient.UsageType.UPLOAD,wrong));
            assertFalse(json.readTree(body.get()).has("dimensions"));
        } finally { factory.shutdown(); }
    }
    @Test void hostedRerankUsesFlatEnvelopeAndDedicatedKey() throws Exception {
        serve("/rerank","{\"results\":[{\"index\":0,\"relevance_score\":0.8}]}");
        var cfg=new HybridSearchProperties(); var r=cfg.getRerank(); r.setProtocol("flat"); r.setModel("fixture-rerank"); r.setUrl(base()+"/rerank"); r.setApiKey("test");
        assertEquals(0,new RerankClient(cfg,mock(ModelProviderConfigService.class),json).rerank("query",List.of("evidence")).get(0).index());
        var sent = json.readTree(body.get());
        assertEquals("fixture-rerank", sent.path("model").asText());
        assertEquals("query", sent.path("query").asText());
        assertEquals(1, sent.path("top_n").asInt());
        assertFalse(sent.has("input"));
        assertEquals("evidence",sent.at("/documents/0").asText()); assertEquals("Bearer test",auth.get());
    }

    @Test void summaryUsesTheSelectedCompatibleEndpointWithNoDeepSeekFallback() throws Exception {
        serve("/chat/completions", "{\"choices\":[{\"delta\":{\"content\":\"fixture summary\"}}]}");
        var service = mock(ModelProviderConfigService.class);
        var selected = new ModelProviderConfigService.ActiveProviderView("hosted", "fixture", "openai-compatible",
                base()+"/chat/completions", "fixture-chat", "fixture-chat-key", null);
        when(service.getActiveProvider("llm")).thenReturn(selected).thenThrow(new IllegalStateException("no provider"));
        var factory = new ModelWebClientFactory(new ModelCallProperties());
        try {
            var client = new DeepSeekClient(factory, new AiProperties(), mock(UsageQuotaService.class), service);
            var result = new com.yizhaoqi.smartpai.entity.SearchResult("fixture", 1, "synthetic evidence", 1.0);
            assertEquals("fixture summary", client.summarize("fixture", "topic", List.of(result)));
            var sent = json.readTree(body.get());
            assertEquals("Bearer fixture-chat-key", auth.get());
            assertEquals("fixture-chat", sent.path("model").asText());
            assertTrue(sent.at("/messages/1/content").asText().contains("synthetic evidence"));
            body.set(null);
            assertThrows(RuntimeException.class, () -> client.summarize("fixture", "topic", List.of(result)));
            assertNull(body.get());
        } finally { factory.shutdown(); }
    }

    @Test void rerankRedirectDoesNotForwardKeyOrDocuments() throws Exception {
        HttpServer other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var arrivals = new java.util.concurrent.atomic.AtomicInteger();
        other.createContext("/sink", exchange -> {
            arrivals.incrementAndGet(); exchange.sendResponseHeaders(204, -1); exchange.close();
        });
        other.start();
        try {
            server.createContext("/v1/rerank", exchange -> {
                exchange.getResponseHeaders().set("Location", "http://127.0.0.1:" + other.getAddress().getPort() + "/sink");
                exchange.sendResponseHeaders(307, -1); exchange.close();
            });
            var props = new HybridSearchProperties(); var cfg = props.getRerank();
            cfg.setProtocol("flat"); cfg.setApiKey("fixture"); cfg.setUrl(base()+"/rerank");
            var client = new RerankClient(props, mock(ModelProviderConfigService.class), json);
            assertThrows(IllegalStateException.class, () -> client.rerank("query", List.of("fixture")));
            assertEquals(0, arrivals.get());
        } finally { other.stop(0); }
    }
}
