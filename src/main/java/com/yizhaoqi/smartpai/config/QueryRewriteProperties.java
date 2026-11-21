package com.yizhaoqi.smartpai.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Optional, bounded query rewriting for the semantic retrieval path only. */
@Data
@Component
@ConfigurationProperties(prefix = "search.query-rewrite")
public class QueryRewriteProperties {
    /** Off until a labeled, corpus-specific A/B evaluation demonstrates a benefit. */
    private boolean enabled = false;
    private long timeoutMillis = 1500;
    /** Preserve a minimum retrieval budget instead of letting rewriting consume the request. */
    private long minRemainingMillis = 3000;
    private int maxInputChars = 2000;
    private int maxOutputChars = 512;
    private int maxTokens = 160;
}
