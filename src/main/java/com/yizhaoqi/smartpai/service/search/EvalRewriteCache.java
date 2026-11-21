package com.yizhaoqi.smartpai.service.search;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.function.Supplier;

/** Explicit, per-evaluation scope. Online searches have no cache and retain their existing behavior. */
public final class EvalRewriteCache {
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();
    private static final ObjectMapper JSON = new ObjectMapper();

    private EvalRewriteCache() { }

    /** LIVE always invokes the supplier and writes a new attempt; REPLAY never falls back to a model call. */
    public record Options(String mode, String modelFingerprint, String sourceAttemptId) {
        public Options {
            mode = mode == null ? "LIVE" : mode;
            if (!mode.equals("LIVE") && !mode.equals("REPLAY")) throw new IllegalArgumentException("Invalid rewrite cache mode");
            if (mode.equals("REPLAY")) safeAttempt(sourceAttemptId);
        }
    }

    public record Context(String caseId, String datasetHash, String query, String modelFingerprint,
                          String identityHash) {
        public Context {
            if (caseId == null || caseId.isBlank() || datasetHash == null || datasetHash.isBlank()
                    || query == null || modelFingerprint == null || modelFingerprint.isBlank()
                    || identityHash == null || identityHash.isBlank()) {
                throw new IllegalArgumentException("Incomplete rewrite cache fingerprint");
            }
        }
    }

    public record Entry(int schemaVersion, String cacheKey, Context context, String configurationFingerprint,
                        String attemptId, String recordedAt, QueryRewriteService.RewriteTrace trace) { }

    public static Scope open(Path directory, Context context, String attemptId, Options options) {
        return new Scope(directory, context, attemptId, options == null ? new Options("LIVE", null, null) : options);
    }

    static Scope current() { return CURRENT.get(); }

    public static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Cannot fingerprint rewrite", e);
        }
    }

    private static void safeAttempt(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{1,100}")) throw new IllegalArgumentException("Invalid rewrite cache attempt id");
    }

    public static final class Scope implements AutoCloseable {
        private final Path directory;
        private final Context context;
        private final String attemptId;
        private final Options options;
        private final Scope previous;

        private Scope(Path directory, Context context, String attemptId, Options options) {
            safeAttempt(attemptId);
            this.directory = directory.toAbsolutePath().normalize();
            this.context = context;
            this.attemptId = attemptId;
            this.options = options;
            this.previous = CURRENT.get();
            CURRENT.set(this);
        }

        QueryRewriteService.RewriteTrace resolve(String query, String configurationFingerprint,
                                                Supplier<QueryRewriteService.RewriteTrace> live) {
            if (!Objects.equals(query, context.query())) throw new IllegalStateException("Rewrite cache query mismatch");
            long start = System.nanoTime();
            try {
                String key = sha256(JSON.writeValueAsString(context) + "\n" + configurationFingerprint);
                Path group = directory.resolve(key);
                if (options.mode().equals("REPLAY")) {
                    Path source = group.resolve(options.sourceAttemptId() + ".json");
                    Entry entry = JSON.readValue(source.toFile(), Entry.class);
                    if (entry.schemaVersion() != 1 || !key.equals(entry.cacheKey()) || !context.equals(entry.context())
                            || !configurationFingerprint.equals(entry.configurationFingerprint())
                            || !options.sourceAttemptId().equals(entry.attemptId()) || entry.trace() == null
                            || !context.query().equals(entry.trace().originalQuery())) {
                        throw new IllegalStateException("Rewrite cache fingerprint mismatch");
                    }
                    return entry.trace().withCache(key, entry.attemptId(), true, (System.nanoTime() - start) / 1_000_000);
                }
                Files.createDirectories(group);
                // Reserve the attempt before any model call; repeated ids must not incur a call or overwrite data.
                Path target = group.resolve(attemptId + ".json");
                try (var output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    QueryRewriteService.RewriteTrace trace = live.get().withCache(key, attemptId, false, 0);
                    JSON.writerWithDefaultPrettyPrinter().writeValue(output, new Entry(1, key, context,
                            configurationFingerprint, attemptId, Instant.now().toString(), trace));
                    return trace;
                }
            } catch (Exception e) {
                throw new IllegalStateException("Rewrite cache " + options.mode() + " failed; no implicit live retry", e);
            }
        }

        @Override public void close() {
            if (CURRENT.get() != this) throw new IllegalStateException("Rewrite cache scope closed out of order");
            if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
        }
    }
}
