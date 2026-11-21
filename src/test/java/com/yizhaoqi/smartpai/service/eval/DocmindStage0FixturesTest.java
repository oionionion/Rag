package com.yizhaoqi.smartpai.service.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.config.HybridSearchProperties;
import com.yizhaoqi.smartpai.config.QueryRewriteProperties;
import com.yizhaoqi.smartpai.config.RagEvalProperties;
import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.service.HybridSearchService;
import com.yizhaoqi.smartpai.service.LlmProviderRouter;
import com.yizhaoqi.smartpai.service.search.EvalRewriteCache;
import com.yizhaoqi.smartpai.service.search.QueryRewriteService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Synthetic fixtures only. All assertions inspect reports read back through the production writer. */
class DocmindStage0FixturesTest {
    @TempDir Path temp;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final HybridSearchService search = mock(HybridSearchService.class);
    private final LlmProviderRouter router = mock(LlmProviderRouter.class);
    private final QueryRewriteProperties rewriteProperties = new QueryRewriteProperties();
    private final QueryRewriteService rewrite = new QueryRewriteService(router, rewriteProperties, json);

    private RagEvalCaseRunner runner() {
        return new RagEvalCaseRunner(search, router, null, new RagEvalProperties(), json, Runnable::run);
    }

    private Path evidenceDir() {
        return Path.of(System.getProperty("docmind.stage0.dir", temp.toString()));
    }

    private EvalCase positive(String id, String query) {
        return new EvalCase(id, query, List.of("md5"), List.of("manual.txt"), "fixture answer", List.of("ES 8.10"));
    }

    private EvalCaseResult collect(EvalCase c, String mode, List<SearchResult> results,
                                   QueryRewriteService.RewriteTrace trace) {
        when(search.searchWithTrace(eq(c.question()), eq("fixture-user"), eq(5), eq(true)))
                .thenReturn(new HybridSearchService.SearchTrace(results, results, List.of(), List.of(), mode, 0, trace));
        return runner().run(c, "fixture-user", 5, HumanReviewSampler.of(0, 1L), true, true);
    }

    private JsonNode persist(String label, List<EvalCaseResult> cases) throws Exception {
        RagEvalProperties p = new RagEvalProperties();
        p.setOutputDir(evidenceDir().resolve("reports").toString());
        var writer = new RagEvalService(runner(), p, new HybridSearchProperties(), null, null, json,
                (java.util.concurrent.ExecutorService) null);
        var report = new EvalReport(UUID.randomUUID().toString().replace("-", ""), label, "SYNTHETIC_FIXTURE_ONLY", 5,
                Instant.now(), Instant.now(), Map.of("fixture", true, "retrievalOnly", true,
                "models", "MOCKED_NO_EXTERNAL_CALLS"), null, Map.of(), cases);
        Path path = writer.writeReport(report);
        JsonNode loaded = json.readTree(path.toFile());
        assertEquals(cases.size(), loaded.path("cases").size());
        assertTrue(loaded.path("config").path("fixture").asBoolean());
        return loaded;
    }

    private void answer(String candidate) {
        when(router.completeReActTurn(anyString(), anyList(), anyList(), anyInt(), any(), any(java.time.Duration.class)))
                .thenReturn(new LlmProviderRouter.ReActTurn(candidate, List.of(), Map.of(), "stop", 25, 12));
    }

    @Test void F1_emptyResultsKeepEveryTraceModeAfterDiskRoundTrip() throws Exception {
        List<String> modes = List.of("HYBRID", "HYBRID_RRF", "BM25_ONLY", "BM25_ONLY_RRF", "KNN_ONLY",
                "KNN_ONLY_RRF", "TEXT_ONLY");
        List<EvalCaseResult> rows = new ArrayList<>();
        for (String mode : modes) rows.add(collect(positive("fixture-empty-" + mode, "空结果夹具"), mode, List.of(), null));
        JsonNode saved = persist("F1-empty-modes", rows);
        for (int i = 0; i < modes.size(); i++) {
            JsonNode row = saved.path("cases").get(i);
            assertEquals(modes.get(i), row.path("retrievalMode").asText());
            assertEquals(0, row.path("retrieved").size());
            assertEquals(0, row.path("firstRelevantRank").intValue());
            assertFalse(row.path("retrievalHit").asBoolean());
            assertNull(rows.get(i).error());
            assertTrue(row.path("answer").isNull());
            assertTrue(row.path("judgeScore").isNull());
        }
        verifyNoInteractions(router);
    }

    @Test void F2_rejectedCandidateAndSpecificMissingIdentifiersSurviveDiskRoundTrip() throws Exception {
        String original = "ES 8.10 中 handler.py 的 retryCount 为什么是 3？";
        List<String> missing = List.of("8.10", "handler.py", "retryCount", "3");
        List<String> types = List.of("VERSION", "FILE_NAME", "CODE_SYMBOL", "NUMBER");
        List<EvalCaseResult> rows = new ArrayList<>();
        for (int i = 0; i < missing.size(); i++) {
            String candidate = original.replace(missing.get(i), "");
            String output = json.writeValueAsString(Map.of("query", candidate));
            answer(output);
            var trace = rewrite.rewrite(original, "fixture-user", true);
            assertEquals(List.of(missing.get(i)), trace.missingIdentifiers());
            String missingValue = missing.get(i);
            String expectedType = types.get(i);
            assertTrue(trace.identifierChecks().stream().anyMatch(c -> c.originalValue().equals(missingValue)
                    && c.type().equals(expectedType) && Boolean.FALSE.equals(c.retained())));
            rows.add(collect(positive("fixture-missing-" + i, original), "HYBRID", List.of(), trace));
        }
        String accepted = "ES 8.10 中 handler.py 的 retryCount 设为 3 的原因";
        answer(json.writeValueAsString(Map.of("query", accepted)));
        rows.add(collect(positive("fixture-valid-rewrite", original), "HYBRID", List.of(), rewrite.rewrite(original, "fixture-user", true)));
        answer("not-json");
        rows.add(collect(positive("fixture-invalid-json", original), "HYBRID", List.of(), rewrite.rewrite(original, "fixture-user", true)));
        JsonNode saved = persist("F2-rewrite-validation", rows);
        for (int i = 0; i < missing.size(); i++) {
            JsonNode t = saved.path("cases").get(i).path("queryRewrite");
            assertEquals("REJECTED_OUTPUT", t.path("status").asText());
            assertEquals("MISSING_IDENTIFIERS", t.path("reason").asText());
            assertEquals(missing.get(i), t.path("missingIdentifiers").get(0).asText());
            assertEquals(original, t.path("effectiveQuery").asText());
            assertEquals(original.replace(missing.get(i), ""), json.readTree(t.path("candidateOutput").asText()).path("query").asText());
            assertTrue(t.path("modelCalled").asBoolean());
        }
        assertEquals(accepted, saved.path("cases").get(4).path("queryRewrite").path("effectiveQuery").asText());
        assertEquals("APPLIED", saved.path("cases").get(4).path("queryRewrite").path("status").asText());
        assertEquals("not-json", saved.path("cases").get(5).path("queryRewrite").path("candidateOutput").asText());
        assertEquals("INVALID_JSON", saved.path("cases").get(5).path("queryRewrite").path("reason").asText());
    }

    @Test void F3_cacheSeparatesConfigurationsAndAttemptsAndReplaysWithoutCallingModel() throws Exception {
        Path cacheDir = evidenceDir().resolve("cache-fixture-" + UUID.randomUUID());
        String q = "ES 怎么查";
        var a = new EvalRewriteCache.Context("fixture-cache", "dataset-sha", q, "model-A", "identity-sha");
        var b = new EvalRewriteCache.Context("fixture-cache", "dataset-sha", q, "model-B", "identity-sha");
        answer("{\"query\":\"ES 检索方法\"}");
        List<QueryRewriteService.RewriteTrace> traces = new ArrayList<>();
        traces.add(cached(cacheDir, a, "attempt01", "LIVE", null));
        traces.add(cached(cacheDir, a, "attempt02", "LIVE", null));
        traces.add(cached(cacheDir, b, "attempt01", "LIVE", null));
        traces.add(cached(cacheDir, a, "replay01", "REPLAY", "attempt01"));
        traces.add(cached(cacheDir, b, "replay02", "REPLAY", "attempt01"));
        traces.add(cached(cacheDir, a, "attempt03", "LIVE", null));
        assertEquals(traces.get(0).cacheKey(), traces.get(1).cacheKey());
        assertNotEquals(traces.get(0).cacheKey(), traces.get(2).cacheKey());
        assertEquals(traces.get(0).effectiveQuery(), traces.get(3).effectiveQuery());
        assertFalse(traces.get(3).modelCalled());
        assertNull(traces.get(3).promptTokens());
        assertEquals("attempt01", traces.get(3).sourceAttemptId());
        assertThrows(IllegalStateException.class, () -> cached(cacheDir, a, "attempt01", "LIVE", null));
        assertThrows(IllegalStateException.class, () -> cached(cacheDir, a, "missing", "REPLAY", "absent"));
        var changedQuery = new EvalRewriteCache.Context("fixture-cache", "dataset-sha", q + "？", "model-A", "identity-sha");
        assertThrows(IllegalStateException.class, () -> cached(cacheDir, changedQuery, "miss", "REPLAY", "attempt01"));
        rewriteProperties.setMaxTokens(161);
        assertThrows(IllegalStateException.class, () -> cached(cacheDir, a, "changed-config", "REPLAY", "attempt01"));
        verify(router, times(4)).completeReActTurn(anyString(), anyList(), anyList(), anyInt(), any(), any(java.time.Duration.class));
        try (var files = Files.walk(cacheDir)) { assertEquals(4L, files.filter(p -> p.toString().endsWith(".json")).count()); }
        List<EvalCaseResult> rows = new ArrayList<>();
        for (int i = 0; i < traces.size(); i++) rows.add(collect(positive("fixture-cache-" + i, q), "HYBRID", List.of(), traces.get(i)));
        JsonNode saved = persist("F3-cache", rows);
        assertEquals("CACHE", saved.path("cases").get(3).path("queryRewrite").path("source").asText());
        assertEquals("LIVE", saved.path("cases").get(5).path("queryRewrite").path("source").asText());
    }

    private QueryRewriteService.RewriteTrace cached(Path dir, EvalRewriteCache.Context context, String attempt,
                                                     String mode, String source) {
        try (var ignored = EvalRewriteCache.open(dir, context, attempt, new EvalRewriteCache.Options(mode, context.modelFingerprint(), source))) {
            return rewrite.rewrite(context.query(), "fixture-user", true);
        }
    }

    @Test void cacheRecordingAndReplayAreWiredThroughTheEvaluationEntryPoint() throws Exception {
        RagEvalProperties properties = new RagEvalProperties();
        properties.setOutputDir(evidenceDir().resolve("integration-" + UUID.randomUUID()).toString());
        java.util.concurrent.ExecutorService executor = mock(java.util.concurrent.ExecutorService.class);
        doAnswer(invocation -> { ((Runnable) invocation.getArgument(0)).run(); return null; })
                .when(executor).execute(any(Runnable.class));
        var service = new RagEvalService(runner(), properties, new HybridSearchProperties(), null, null,
                json, executor, rewriteProperties);
        EvalCase c = positive("fixture-eval-cache", "ES 怎么查");
        answer("{\"query\":\"ES 检索方法\"}");
        when(search.searchWithTrace(c.question(), "fixture-user", 5, true)).thenAnswer(invocation ->
                new HybridSearchService.SearchTrace(List.of(), List.of(), List.of(), List.of(), "HYBRID", 0,
                        rewrite.rewrite(c.question(), "fixture-user", true)));
        var live = service.start(List.of(c), "SYNTHETIC_FIXTURE_ONLY", 5, "fixture-live", "fixture-user", "fixture-user",
                true, true, new EvalRewriteCache.Options("LIVE", "fixture-model-fingerprint", null));
        var replay = service.start(List.of(c), "SYNTHETIC_FIXTURE_ONLY", 5, "fixture-replay", "fixture-user", "fixture-user",
                true, true, new EvalRewriteCache.Options("REPLAY", "fixture-model-fingerprint", live.runId()));
        assertEquals(RagEvalService.RunState.SUCCEEDED, live.state());
        assertEquals(RagEvalService.RunState.SUCCEEDED, replay.state());
        JsonNode a = service.readReport(live.runId()).orElseThrow().path("cases").get(0).path("queryRewrite");
        JsonNode b = service.readReport(replay.runId()).orElseThrow().path("cases").get(0).path("queryRewrite");
        assertEquals("LIVE", a.path("source").asText());
        assertEquals("CACHE", b.path("source").asText());
        assertEquals(a.path("effectiveQuery"), b.path("effectiveQuery"));
        assertEquals(live.runId(), b.path("sourceAttemptId").asText());
        assertFalse(b.path("modelCalled").asBoolean());
        verify(router, times(1)).completeReActTurn(anyString(), anyList(), anyList(), anyInt(), any(), any(java.time.Duration.class));
    }

    @Test void F4_matchedPhrasesRequireCorrectDocumentAndSurviveNormalizationAndDisk() throws Exception {
        EvalCase c = positive("fixture-evidence", "ES 版本是多少？");
        SearchResult wrongDoc = chunk("other", "other.txt", 1, "ES 8.10");
        SearchResult wrongText = chunk("md5", "manual.txt", 2, "没有目标短语");
        SearchResult right = chunk("md5", "manual.txt", 3, "部署 ＥＳ\u2003８．１０ 完成");
        var results = List.of(wrongDoc, wrongText, right);
        var row = collect(c, "HYBRID", results, null);
        JsonNode saved = persist("F4-evidence", List.of(row)).path("cases").get(0);
        assertEquals(3, saved.path("firstRelevantRank").asInt());
        assertFalse(saved.path("retrieved").get(0).path("relevant").asBoolean());
        assertFalse(saved.path("retrieved").get(1).path("relevant").asBoolean());
        assertTrue(saved.path("retrieved").get(2).path("relevant").asBoolean());
        assertEquals("ES 8.10", saved.path("retrieved").get(2).path("matchedEvidence").get(0).asText());
        assertEquals("RERANK", saved.path("retrieved").get(2).path("scoreType").asText());
        assertEquals(right.getTextContent(), saved.path("retrieved").get(2).path("textContent").asText());
        assertEquals(0, saved.path("retrieved").get(0).path("matchedEvidence").size());
        verifyNoInteractions(router);
    }

    private SearchResult chunk(String md5, String name, int id, String text) {
        return new SearchResult(md5, id, text, .9, "fixture-user", "fixture-org", false, name, null, null, "HYBRID", null);
    }
}
