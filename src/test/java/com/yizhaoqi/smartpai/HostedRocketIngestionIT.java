package com.yizhaoqi.smartpai;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.queue.FileTaskPublisher;
import com.yizhaoqi.smartpai.queue.RocketFileTransport;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.service.index.KnowledgeIndexNames;
import com.yizhaoqi.smartpai.utils.JwtUtils;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.DigestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Run explicitly inside the disposable loopback-only netns. Only the embedding HTTP endpoint is simulated. */
@EnabledIfEnvironmentVariable(named = "DOCMIND_TEST_FULL_STACK", matches = "1")
class HostedRocketIngestionIT {
    private static final String MYSQL = "jdbc:mysql://127.0.0.1:13307/";
    private static final String JDBC_OPTIONS = "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC";
    private static final String ES = "http://127.0.0.1:19200";
    private static final String MODEL = "docmind-ingestion-it";
    private static final float[] VECTOR = {0, 1, 0, 0, 0, 0, 0, 0};
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String run = UUID.randomUUID().toString().replace("-", "");
    private final List<String> markers = List.of("txtproof" + run, "pdfproof" + run);

    @Test void uploadAndMergeIndexBothDocumentsThroughRocket() throws Exception {
        for (var nic : NetworkInterface.networkInterfaces().toList()) {
            assertThat(nic.isUp() && !nic.isLoopback()).as("non-loopback interface %s must be down", nic.getName()).isFalse();
        }
        // Production writes to a fixed alias. Never let the initializer modify a non-test index.
        try {
            var mapping = RestClient.create(ES).get().uri("/knowledge_base/_mapping").retrieve().body(JsonNode.class);
            String expected = KnowledgeIndexNames.versionedIndexName("aliyun:" + MODEL + ":" + VECTOR.length);
            assertThat(mapping.size()).isEqualTo(1);
            assertThat(mapping.has(expected)).as("expected fixture index %s", expected).isTrue();
        } catch (HttpClientErrorException.NotFound freshCluster) { /* real index initializer creates it */ }

        String db = "docmind_it_" + run;
        try (var admin = DriverManager.getConnection(MYSQL + JDBC_OPTIONS, "root", ""); var ddl = admin.createStatement()) {
            ddl.execute("CREATE DATABASE " + db + " CHARACTER SET utf8mb4"); // never adopt an existing DB
            try {
                var stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                stub.createContext("/v1/embeddings", this::embed);
                stub.start();
                try (var app = start(db, "http://127.0.0.1:" + stub.getAddress().getPort() + "/v1")) {
                    assertThat(app.getBean(FileTaskPublisher.class)).isInstanceOf(RocketFileTransport.class);
                    var minio = app.getBean(MinioClient.class);
                    if (!minio.bucketExists(BucketExistsArgs.builder().bucket("uploads").build())) {
                        minio.makeBucket(MakeBucketArgs.builder().bucket("uploads").build());
                    }
                    var jwt = app.getBean(JwtUtils.class);
                    String token = jwt.generateToken("ingestion-it");
                    var http = RestClient.builder().baseUrl("http://127.0.0.1:" + app.getEnvironment()
                            .getRequiredProperty("local.server.port") + "/api/v1/upload")
                            .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token).build();
                    String user = jwt.extractUserIdFromToken(token);
                    ingest(app, http, user, "fixture.txt", markers.get(0),
                            ("Synthetic handover evidence: " + markers.get(0)).getBytes(StandardCharsets.UTF_8));
                    ingest(app, http, user, "fixture.pdf", markers.get(1), pdf(markers.get(1)));
                } finally { stub.stop(0); }
            } finally { ddl.execute("DROP DATABASE " + db); }
        }
    }

    private ConfigurableApplicationContext start(String db, String base) {
        return SpringApplication.run(SmartPaiApplication.class,
                "--spring.profiles.active=test,hosted-rocketmq", "--server.address=127.0.0.1", "--server.port=0",
                "--knowledge.bootstrap.enabled=false", "--knowledge.conflict.enabled=false",
                "--admin.bootstrap.enabled=true", "--admin.bootstrap.username=ingestion-it", "--admin.bootstrap.password=" + run,
                "--spring.datasource.url=" + MYSQL + db + JDBC_OPTIONS, "--spring.datasource.username=root", "--spring.datasource.password=",
                "--spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver", "--spring.jpa.hibernate.ddl-auto=update",
                "--spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.MySQLDialect",
                "--spring.data.redis.host=127.0.0.1", "--spring.data.redis.port=16379", "--spring.data.redis.database=15", "--spring.data.redis.password=",
                "--elasticsearch.host=127.0.0.1", "--elasticsearch.port=19200", "--elasticsearch.scheme=http",
                "--elasticsearch.username=", "--elasticsearch.password=", "--elasticsearch.init.enabled=true",
                "--minio.endpoint=http://127.0.0.1:19000", "--minio.publicUrl=http://127.0.0.1:19000", "--minio.bucketName=uploads",
                "--minio.accessKey=docmindtest", "--minio.secretKey=docmindtest-local-only",
                "--file.processing.rocketmq.nameserver=127.0.0.1:19876", "--file.processing.rocketmq.topic=ITFiles" + run,
                "--file.processing.rocketmq.group=ITWorkers" + run, "--usage-quota.use-user-token-balance=false",
                "--embedding.api.url=" + base, "--embedding.api.model=" + MODEL, "--embedding.api.dimension=" + VECTOR.length, "--embedding.api.key=local-stub",
                "--docmind.models.embedding.url=" + base, "--docmind.models.embedding.model=" + MODEL,
                "--docmind.models.embedding.dimension=" + VECTOR.length, "--docmind.models.embedding.api-key=local-stub",
                "--deepseek.api.url=" + base, "--deepseek.api.key=", "--docmind.models.chat.url=" + base, "--docmind.models.chat.model=unused", "--docmind.models.chat.api-key=unused",
                "--docmind.ocr.url=" + base + "/chat/completions", "--docmind.ocr.api-key=", "--docmind.ocr.all-pages=false",
                "--search.hybrid.rerank.enabled=false", "--search.hybrid.rerank.url=" + base + "/rerank");
    }

    private void ingest(ConfigurableApplicationContext app, RestClient http, String user, String name, String marker, byte[] bytes) throws Exception {
        String md5 = DigestUtils.md5DigestAsHex(bytes);
        var form = new MultipartBodyBuilder();
        form.part("fileMd5", md5); form.part("fileName", name); form.part("chunkIndex", "0");
        form.part("totalSize", String.valueOf(bytes.length)); form.part("totalChunks", "1");
        form.part("file", bytes).filename(name);
        var upload = http.post().uri("/chunk").contentType(MediaType.MULTIPART_FORM_DATA).body(form.build()).retrieve().body(JsonNode.class);
        assertThat(upload.at("/data/uploaded/0").asInt(-1)).isZero();
        assertThat(app.getBean(StringRedisTemplate.class).opsForValue().getBit("upload:" + user + ":" + md5, 0)).isTrue();
        var merge = http.post().uri("/merge").contentType(MediaType.APPLICATION_JSON).body(Map.of("fileMd5", md5, "fileName", name))
                .retrieve().body(JsonNode.class);
        assertThat(merge.path("code").asInt()).isEqualTo(200);

        var uploads = app.getBean(FileUploadRepository.class);
        var sql = app.getBean(JdbcTemplate.class);
        await().alias(name + " outbox and leased worker").pollInterval(Duration.ofMillis(500)).atMost(Duration.ofSeconds(120)).untilAsserted(() -> {
            var row = uploads.findFirstByFileMd5AndUserIdOrderByCreatedAtDesc(md5, user).orElseThrow();
            var outbox = sql.queryForList("SELECT status, last_error FROM file_processing_outbox WHERE file_md5=? AND task_type='UPLOAD_PROCESS'", md5);
            assertThat(outbox).as("outbox %s", outbox).singleElement().satisfies(o -> assertThat(o.get("status")).isEqualTo("SENT"));
            assertThat(row.getVectorizationStatus()).as("%s: %s", name, row.getVectorizationErrorMessage()).isEqualTo(FileUpload.VECTORIZATION_STATUS_COMPLETED);
            assertThat(row.getStatus()).isEqualTo(FileUpload.STATUS_COMPLETED);
            assertThat(row.getProcessingStartedAt()).isNotNull();
            assertThat(row.getActualChunkCount()).isPositive();
            assertThat(row.getActualEmbeddingTokens()).isEqualTo(7L * row.getActualChunkCount());
        });
        var es = app.getBean(ElasticsearchClient.class);
        es.indices().refresh(r -> r.index(KnowledgeIndexNames.ALIAS));
        var hits = es.search(s -> s.index(KnowledgeIndexNames.ALIAS).query(q -> q.bool(b -> b
                .filter(f -> f.term(t -> t.field("fileMd5").value(md5)))
                .must(m -> m.match(t -> t.field("textContent").query(marker))))), EsDocument.class).hits().hits();
        assertThat(hits).isNotEmpty();
        var evidence = hits.get(0).source();
        assertThat(evidence.getFileName()).isEqualTo(name);
        assertThat(evidence.getTextContent()).contains(marker);
        assertThat(evidence.getVector()).containsExactly(VECTOR);
        if (name.endsWith(".pdf")) assertThat(evidence.getPageNumber()).isEqualTo(1);
    }

    // Only authenticated embedding calls containing the actual parsed fixture text receive a vector.
    private void embed(HttpExchange exchange) throws IOException {
        try {
            var req = JSON.readTree(exchange.getRequestBody());
            var inputs = req.path("input");
            if (!"POST".equals(exchange.getRequestMethod()) || !"Bearer local-stub".equals(exchange.getRequestHeaders().getFirst("Authorization"))
                    || !MODEL.equals(req.path("model").asText()) || !inputs.isArray() || inputs.isEmpty()) {
                exchange.sendResponseHeaders(400, -1); return;
            }
            var data = JSON.createArrayNode();
            for (var text : inputs) {
                if (markers.stream().noneMatch(text.asText()::contains)) { exchange.sendResponseHeaders(422, -1); return; }
                data.addObject().put("index", data.size() - 1).set("embedding", JSON.valueToTree(VECTOR));
            }
            byte[] body = JSON.writeValueAsBytes(Map.of("data", data, "usage", Map.of("total_tokens", 7 * data.size())));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        } finally { exchange.close(); }
    }

    private static byte[] pdf(String marker) throws IOException {
        try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
            var page = new PDPage(); doc.addPage(page);
            try (var text = new PDPageContentStream(doc, page)) {
                text.beginText(); text.setFont(PDType1Font.HELVETICA, 12); text.newLineAtOffset(40, 720);
                text.showText("Synthetic PDF evidence: " + marker); text.endText();
            }
            doc.save(out); return out.toByteArray();
        }
    }
}
