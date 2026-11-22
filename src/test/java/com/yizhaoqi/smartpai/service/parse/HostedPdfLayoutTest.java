package com.yizhaoqi.smartpai.service.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.service.ParseService;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.InetSocketAddress;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Synthetic PDFs and an HTTP loopback only. These fixtures test routing, not model accuracy. */
class HostedPdfLayoutTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HostedPdfOcr NATIVE = new HostedPdfOcr("", "", "fixture", 5, false, JSON);

    @Test void onlyHostedPdfsSkipUploadEstimateWhileContentSniffStillProtectsTheStream() throws Exception {
        var service = new ParseService();
        ReflectionTestUtils.setField(service, "pdfParsingEngine", "hosted-api");
        ReflectionTestUtils.setField(service, "bufferSize", 8192);
        assertTrue(service.skipsUploadEstimate("report.PdF"));
        assertFalse(service.skipsUploadEstimate("report.pdf.txt")); assertFalse(service.skipsUploadEstimate(null));
        try (var pdf = new PDDocument()) {
            pdf.addPage(new PDPage());
            assertTrue(assertThrows(IOException.class, () -> service.estimateEmbeddingUsage(input(pdf))).getMessage().contains("synchronous estimate"));
        }
        ReflectionTestUtils.setField(service, "pdfParsingEngine", "liteparse");
        assertFalse(service.skipsUploadEstimate("report.pdf"));
    }

    @Test void blankPagesNeverAcquireAnInventedTranscript() throws Exception {
        try (var doc = new PDDocument()) {
            doc.addPage(new PDPage());
            assertTrue(assertThrows(IOException.class, () -> NATIVE.read(input(doc))).getMessage().contains("No readable"));
        }
    }

    @Test void nativeColumnsReadDownBeforeAcrossWithPhysicalPageNumbers() throws Exception {
        try (var doc = new PDDocument()) {
            doc.addPage(new PDPage());
            var page = new PDPage(); doc.addPage(page);
            try (var pen = new PDPageContentStream(doc, page)) {
                text(pen, 40, 680, "left --start"); text(pen, 350, 680, "right --open");
                text(pen, 40, 650, "left --stop");  text(pen, 350, 650, "right --close");
            }
            var pages = NATIVE.read(input(doc));
            assertEquals(1, pages.size()); assertEquals(2, pages.get(0).number());
            assertEquals(List.of("left --start", "left --stop", "right --open", "right --close"),
                    pages.get(0).text().lines().filter(s -> !s.isBlank()).toList());
        }
    }

    @Test void imageBelowNativeHeaderUsesOnlyTheVisibleCropAndDoesNotDuplicateOverlay() throws Exception {
        try (var api = new FixtureApi("scan body"); var doc = new PDDocument()) {
            var page = new PDPage(); doc.addPage(page);
            var scan = bitmap(false);
            try (var pen = new PDPageContentStream(doc, page)) {
                text(pen, 60, 740, "Native heading");
                pen.drawImage(LosslessFactory.createFromImage(doc, scan), 50, 380, 480, 200);
                text(pen, 60, 450, "partial overlay");
                text(pen, 60, 100, "Native footer");
            }
            String result = api.reader().read(input(doc)).get(0).text();
            assertEquals(List.of("Native heading", "scan body", "Native footer"), result.lines().filter(s -> !s.isBlank()).toList());
            assertEquals(List.of("OCR:"), api.prompts); assertEquals(List.of("fixture"), api.models);
            assertTrue(api.widths.get(0) > 2 * api.heights.get(0), "not a whole-page render");
        }
    }

    @Test void nativeRuledTableSavesRowsWithFirstRowContextAndPageScopedEvidence() throws Exception {
        try (var doc = new PDDocument()) {
            doc.addPage(new PDPage()); nativeGrid(doc, "blue", "-30"); nativeGrid(doc, "green", "45");
            var service = new ParseService(); var repo = mock(DocumentVectorRepository.class);
            ReflectionTestUtils.setField(service, "documentVectorRepository", repo);
            ReflectionTestUtils.setField(service, "hostedPdfOcr", NATIVE);
            ReflectionTestUtils.setField(service, "pdfParsingEngine", "hosted-api");
            ReflectionTestUtils.setField(service, "bufferSize", 8192);
            ReflectionTestUtils.setField(service, "chunkSize", 256);
            service.parseAndSave("fixture", input(doc), "alice", "ENG", false);
            var saved = ArgumentCaptor.forClass(DocumentVector.class);
            verify(repo, atLeast(2)).save(saved.capture());
            var rows = saved.getAllValues();
            for (int page = 2; page <= 3; page++) {
                String version = page == 2 ? "blue" : "green";
                var row = rows.stream().filter(v -> v.getTextContent().contains(version)).findFirst().orElseThrow();
                assertEquals(page, row.getPageNumber()); assertEquals("ENG", row.getOrgTag()); assertFalse(row.isPublic());
                assertTrue(row.getTextContent().contains("C1=Version")); assertTrue(row.getTextContent().contains("C2=Limit (ms)"));
                assertTrue(row.getTextContent().contains("C1=" + version)); assertTrue(row.getTextContent().contains("C2=" + (page == 2 ? "-30" : "45")));
                assertFalse(row.getTextContent().contains(page == 2 ? "green" : "blue"));
                assertEquals(version, row.getAnchorText());
            }
        }
    }

    @Test void overBudgetTableRowDoesNotLeaveEarlierNativePageSaved() throws Exception {
        try (var doc = new PDDocument()) {
            var page = new PDPage(); doc.addPage(page);
            try (var pen = new PDPageContentStream(doc, page)) { text(pen, 40, 650, "Prelude"); }
            nativeGrid(doc, "blue", "-30");
            var service = new ParseService(); var repo = mock(DocumentVectorRepository.class);
            ReflectionTestUtils.setField(service, "documentVectorRepository", repo);
            ReflectionTestUtils.setField(service, "hostedPdfOcr", NATIVE);
            ReflectionTestUtils.setField(service, "pdfParsingEngine", "hosted-api");
            ReflectionTestUtils.setField(service, "bufferSize", 8192); ReflectionTestUtils.setField(service, "chunkSize", 12);
            var failure = assertThrows(IOException.class, () -> service.parseAndSave("fixture", input(doc)));
            assertTrue(failure.getMessage().contains("page 2")); verifyNoInteractions(repo);
        }
    }

    @Test void scannedGridUsesTablePromptAndChecksPhysicalDimensions() throws Exception {
        try (var api = new FixtureApi("<fcel>Version<fcel>Limit (ms)<nl><fcel>A<fcel>-12<nl>"); var doc = scannedGrid()) {
            String result = api.reader().read(input(doc)).get(0).text();
            assertTrue(result.contains("C1=Version")); assertTrue(result.contains("C2=Limit (ms)"));
            assertTrue(result.contains("C1=A")); assertTrue(result.contains("C2=-12"));
            assertEquals(List.of("Table Recognition:"), api.prompts); assertEquals(List.of("fixture"), api.models);
        }
        for (String invalid : List.of("<fcel>Version<fcel>Limit<nl><fcel>A<nl>",
                "<fcel>Version<lcel><nl><fcel>A<fcel>100<nl>")) {
            try (var api = new FixtureApi(invalid); var doc = scannedGrid()) {
                var failure = assertThrows(IOException.class, () -> api.reader().read(input(doc)));
                assertTrue(failure.getMessage().contains("page 1")); assertEquals(1, api.prompts.size());
            }
        }
    }

    @Test void explicitMarkdownHeaderKeepsAnEmptyCellEmpty() throws Exception {
        try (var api = new FixtureApi("|Version|Limit (ms)|\n|---|---|\n|B||"); var doc = scannedGrid()) {
            var rows = api.reader().readBlocks(input(doc));
            assertEquals(List.of(new HostedPdfOcr.Block(1, "表头 C1=Version | C2=Limit (ms)\nR2 C1=B | C2=", "B")), rows);
        }
    }

    @Test void ambiguousUnruledScanIsNotInventedAsRowsOrProse() throws Exception {
        try (var doc = new PDDocument()) {
            var page = new PDPage(); doc.addPage(page);
            var image = new BufferedImage(480, 200, BufferedImage.TYPE_INT_RGB); var g = image.createGraphics();
            g.setColor(Color.WHITE); g.fillRect(0,0,480,200); g.setColor(Color.BLACK);
            for (int y : new int[]{32,84,138}) { g.drawString("version", 30, y); g.drawString("limit", 265,y); } g.dispose();
            try (var pen = new PDPageContentStream(doc,page)) {
                pen.drawImage(LosslessFactory.createFromImage(doc, image), 55,400,480,200);
            }
            var failure = assertThrows(IOException.class, () -> NATIVE.read(input(doc)));
            assertTrue(failure.getMessage().contains("page 1")); assertTrue(failure.getMessage().contains("Ambiguous"));
        }
    }

    private static PDDocument scannedGrid() throws IOException {
        var doc = new PDDocument(); var page = new PDPage(); doc.addPage(page);
        try (var pen = new PDPageContentStream(doc, page)) {
            pen.drawImage(LosslessFactory.createFromImage(doc, bitmap(true)), 60, 400, 480, 200);
        }
        return doc;
    }
    private static BufferedImage bitmap(boolean table) {
        var img = new BufferedImage(480, 200, BufferedImage.TYPE_INT_RGB); var g = img.createGraphics();
        g.setColor(Color.WHITE); g.fillRect(0, 0, 480, 200); g.setColor(Color.BLACK);
        if (table) {
            for (int x : new int[]{10, 230, 465}) g.drawLine(x, 10, x, 185);
            for (int y : new int[]{10, 95, 185}) g.drawLine(10, y, 465, y);
            g.drawString("Version", 16, 52); g.drawString("Limit (ms)", 240, 52);
            g.drawString("A", 16, 145); g.drawString("-12", 240, 145);
        } else g.drawString("scan body", 40, 80);
        g.dispose(); return img;
    }
    private static void nativeGrid(PDDocument doc, String version, String limit) throws IOException {
        var page = new PDPage(); doc.addPage(page);
        try (var pen = new PDPageContentStream(doc, page)) {
            for (int x : new int[]{60, 270, 510}) { pen.moveTo(x, 530); pen.lineTo(x, 630); }
            for (int y : new int[]{530, 580, 630}) { pen.moveTo(60, y); pen.lineTo(510, y); } pen.stroke();
            text(pen, 70, 605, "Version"); text(pen, 280, 605, "Limit (ms)");
            text(pen, 70, 555, version); text(pen, 280, 555, limit);
        }
    }
    private static void text(PDPageContentStream pen, int x, int y, String value) throws IOException {
        pen.beginText(); pen.setFont(PDType1Font.HELVETICA, 12); pen.newLineAtOffset(x, y); pen.showText(value); pen.endText();
    }
    private static ByteArrayInputStream input(PDDocument doc) throws IOException {
        var bytes = new ByteArrayOutputStream(); doc.save(bytes); return new ByteArrayInputStream(bytes.toByteArray());
    }
    private static final class FixtureApi implements AutoCloseable {
        final HttpServer server;
        final List<String> prompts = new ArrayList<>(), models = new ArrayList<>();
        final List<Integer> widths = new ArrayList<>(), heights = new ArrayList<>();
        FixtureApi(String response) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/ocr", ex -> {
                try {
                    var request = JSON.readTree(ex.getRequestBody()); models.add(request.path("model").asText());
                    prompts.add(request.at("/messages/0/content/1/text").asText());
                    String uri = request.at("/messages/0/content/0/image_url/url").asText();
                    var img = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(uri.substring(uri.indexOf(',') + 1))));
                    widths.add(img.getWidth()); heights.add(img.getHeight());
                    var bytes = JSON.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", Map.of("content", response)))));
                    ex.getResponseHeaders().set("Content-Type", "application/json"); ex.sendResponseHeaders(200, bytes.length);
                    ex.getResponseBody().write(bytes);
                } finally { ex.close(); }
            }); server.start();
        }
        HostedPdfOcr reader() { return new HostedPdfOcr("http://127.0.0.1:" + server.getAddress().getPort() + "/ocr", "test", "fixture", 5, false, JSON); }
        public void close() { server.stop(0); }
    }
}
