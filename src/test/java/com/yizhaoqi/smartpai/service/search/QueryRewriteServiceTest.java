package com.yizhaoqi.smartpai.service.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.client.resilience.ModelCallPriority;
import com.yizhaoqi.smartpai.config.QueryRewriteProperties;
import com.yizhaoqi.smartpai.service.LlmProviderRouter;
import com.yizhaoqi.smartpai.utils.RequestDeadline;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class QueryRewriteServiceTest {
    private final LlmProviderRouter router = mock(LlmProviderRouter.class);
    private final QueryRewriteProperties properties = new QueryRewriteProperties();
    private final QueryRewriteService service = new QueryRewriteService(router, properties, new ObjectMapper());

    private void answer(String content) {
        when(router.completeReActTurn(eq("7"), anyList(), anyList(), anyInt(), eq(ModelCallPriority.ONLINE), any(Duration.class)))
                .thenReturn(new LlmProviderRouter.ReActTurn(content, List.of(), Map.of(), "stop", 25, 12));
    }

    @Test
    void defaultOffAndExplicitBaselineNeverCallModel() {
        assertEquals(QueryRewriteService.Status.DISABLED, service.rewrite("怎么检索", "7", null).status());
        properties.setEnabled(true);
        assertEquals(QueryRewriteService.Status.DISABLED, service.rewrite("怎么检索", "7", false).status());
        verifyNoInteractions(router);
    }

    @Test
    void rewriteKeepsIdentifiersAndUsesBoundedToolFreeCall() {
        String query = "上次那个 ES 8.10 混合检索怎么弄的来着";
        answer("{\"query\":\"ES 8.10 混合检索的实现方法\"}");
        var trace = service.rewrite(query, "7", true);
        assertEquals(QueryRewriteService.Status.APPLIED, trace.status());
        assertEquals("ES 8.10 混合检索的实现方法", trace.effectiveQuery());
        assertEquals(query, trace.originalQuery());
        assertEquals(25, trace.promptTokens());
        assertEquals(12, trace.completionTokens());
        verify(router).completeReActTurn(eq("7"), anyList(), eq(List.of()), eq(160),
                eq(ModelCallPriority.ONLINE), eq(Duration.ofMillis(1500)));
    }

    @Test
    void malformedOrInventedStructureFallsBack() {
        for (String output : List.of("not json", "[]", "{\"query\":\"\"}", "{\"query\":\"解释\",\"answer\":\"猜测\"}")) {
            answer(output);
            assertEquals("ES 怎么查", service.rewrite("ES 怎么查", "7", true).effectiveQuery());
        }
    }

    @Test
    void droppedIdentifiersAndQuotedTextAreRejected() {
        answer("{\"query\":\"Elasticsearch 检索方法\"}");
        var trace = service.rewrite("ES 8.10 的“父子检索”怎么用", "7", true);
        assertEquals(QueryRewriteService.Status.REJECTED_OUTPUT, trace.status());
        assertEquals(trace.originalQuery(), trace.effectiveQuery());
    }

    @Test
    void timeoutAndProviderFailureFallBackWithDistinctStatus() {
        when(router.completeReActTurn(anyString(), anyList(), anyList(), anyInt(), any(), any(Duration.class)))
                .thenThrow(new RuntimeException(new TimeoutException("budget expired")));
        assertEquals(QueryRewriteService.Status.TIMEOUT, service.rewrite("怎么查", "7", true).status());
        when(router.completeReActTurn(anyString(), anyList(), anyList(), anyInt(), any(), any(Duration.class)))
                .thenThrow(new IllegalStateException("model down"));
        var trace = service.rewrite("怎么查", "7", true);
        assertEquals(QueryRewriteService.Status.FAILED, trace.status());
        assertEquals("怎么查", trace.effectiveQuery());
        assertNull(trace.promptTokens(), "failed requests do not pretend token usage is known");
    }

    @Test
    void insufficientTimeSkipsBeforeModelAndScopeIsRestored() {
        try (var ignored = RequestDeadline.open(RequestDeadline.after(Duration.ofSeconds(1)))) {
            assertEquals(QueryRewriteService.Status.SKIPPED_BUDGET, service.rewrite("怎么查", "7", true).status());
        }
        assertTrue(RequestDeadline.remaining().isEmpty());
        verifyNoInteractions(router);
    }

    @Test
    void requestDeadlineCapsBudgetAndLeavesRetrievalReserve() {
        properties.setTimeoutMillis(5000);
        properties.setMinRemainingMillis(3000);
        answer("{\"query\":\"检索方法\"}");
        try (var ignored = RequestDeadline.open(RequestDeadline.after(Duration.ofMillis(3500)))) {
            service.rewrite("怎么查", "7", true);
        }
        verify(router).completeReActTurn(anyString(), anyList(), anyList(), anyInt(), any(),
                argThat((Duration duration) -> duration.toMillis() > 0 && duration.toMillis() <= 500));
    }

    @Test
    void oversizedInputAndInterruptSkipWithoutModel() {
        properties.setMaxInputChars(2);
        assertEquals(QueryRewriteService.Status.SKIPPED_INPUT, service.rewrite("三个字", "7", true).status());
        Thread.currentThread().interrupt();
        try {
            assertEquals(QueryRewriteService.Status.SKIPPED_INTERRUPTED, service.rewrite("查", "7", true).status());
        } finally {
            Thread.interrupted();
        }
        verifyNoInteractions(router);
    }

    @Test
    void unchangedQueryAndLargeOutputAreReportedWithoutApplyingRewrite() {
        answer("{\"query\":\"ES 检索\"}");
        assertEquals(QueryRewriteService.Status.UNCHANGED, service.rewrite("ES 检索", "7", true).status());
        properties.setMaxOutputChars(2);
        assertEquals(QueryRewriteService.Status.REJECTED_OUTPUT, service.rewrite("ES 检索", "7", true).status());
    }
}
