package com.yizhaoqi.smartpai.service.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import javax.imageio.ImageIO;
import java.awt.Rectangle;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.URI;
import java.time.Duration;
import java.util.*;

/** Opt-in, single-model HTTP OCR. Never falls back to a second model or local weights. */
@Component
public class HostedPdfOcr {
    private final String url, key, model;
    private final int maxPages;
    private final boolean allPages;
    private final ObjectMapper json;
    private final WebClient http = WebClient.builder().codecs(c -> c.defaultCodecs().maxInMemorySize(4*1024*1024)).build();

    public HostedPdfOcr(@Value("${docmind.ocr.url:}") String url, @Value("${docmind.ocr.api-key:}") String key,
                        @Value("${docmind.ocr.model:PaddleOCR-VL-1.5}") String model, @Value("${docmind.ocr.max-pages:100}") int maxPages,
                        @Value("${docmind.ocr.all-pages:false}") boolean allPages, ObjectMapper json) {
        this.url=url; this.key=key; this.model=model; this.maxPages=maxPages; this.allPages=allPages; this.json=json;
    }

    public record Page(int number, String text) {}
    /** A non-null rowAnchor is a verbatim cell value, not the generated row/column labels. */
    public record Block(int pageNumber, String text, String rowAnchor) {}

    public List<Page> read(InputStream input) throws IOException {
        Map<Integer, StringJoiner> pages = new LinkedHashMap<>();
        for (Block block : readBlocks(input)) {
            pages.computeIfAbsent(block.pageNumber(), k -> new StringJoiner("\n\n")).add(block.text());
        }
        return pages.entrySet().stream().map(e -> new Page(e.getKey(), e.getValue().toString())).toList();
    }

    public List<Block> readBlocks(InputStream input) throws IOException {
        List<Block> result = new ArrayList<>();
        try (var pdf = PDDocument.load(input, MemoryUsageSetting.setupMixed(8L << 20, 256L << 20))) {
            if (pdf.isEncrypted()) throw new IOException("Encrypted PDF is unsupported");
            if (pdf.getNumberOfPages() > maxPages) throw new IOException("Hosted PDF page limit exceeded");
            var renderer = new PDFRenderer(pdf);
            renderer.setSubsamplingAllowed(true);
            long retainedChars = 0;
            for (int page = 1; page <= pdf.getNumberOfPages(); page++) {
                int start = result.size();
                try {
                    readPage(pdf, renderer, page, result);
                    for (int i = start; i < result.size(); i++) retainedChars += result.get(i).text().length();
                    if (retainedChars > 4_000_000) throw new IOException("Hosted PDF text budget exceeded");
                }
                catch (IOException e) { throw new IOException("PDF page " + page + ": " + e.getMessage(), e); }
            }
        }
        if (result.isEmpty()) throw new IOException("No readable PDF content");
        return result;
    }

    private void readPage(PDDocument pdf, PDFRenderer renderer, int page, List<Block> out) throws IOException {
        var pdPage = pdf.getPage(page-1); var box = pdPage.getCropBox();
        double width = box.getWidth(), height = box.getHeight();
        if (!Double.isFinite(width) || !Double.isFinite(height) || width <= 0 || height <= 0) throw new IOException("Invalid page bounds");
        var layout = new PdfPageLayout(pdf, page);
        boolean horizontal = pdPage.getRotation() == 0 && !layout.rotatedText;
        boolean nativeText = !layout.plain.isBlank() && legible(layout.plain);
        if (!allPages && nativeText && layout.image == null && !layout.complexImages && !layout.paintedPath) {
            if (horizontal) appendNative(page, layout, layout.words, out);
            else out.add(new Block(page, layout.plain, null));
            return;
        }
        float scale = (float)Math.min(2.0, 2048.0 / Math.max(width, height));
        var img = renderer.renderImage(page-1, scale, ImageType.GRAY);
        try {
            var full = new Rectangle(0, 0, img.getWidth(), img.getHeight());
            if (!PdfRuledTable.hasInk(img, full)) return; // Do not send blank pages to a generative OCR endpoint.
            double sx = img.getWidth() / width, sy = img.getHeight() / height;
            if (!allPages && !nativeText && horizontal && !layout.complexImages && layout.image != null) {
                Rectangle image = pixels(layout.image, sx, sy).intersection(full);
                // A lone scan on an otherwise empty sheet: use its own width for grid/gutter detection.
                if (!image.isEmpty() && !hasInkOutside(img, image)) { appendVisual(page, crop(img, image), out); return; }
            }
            if (allPages || !nativeText || !horizontal || layout.complexImages) {
                appendVisual(page, img, out);
            } else if (layout.image != null) {
                Rectangle region = pixels(layout.image, sx, sy).intersection(full);
                if (region.isEmpty()) throw new IOException("Unrenderable image region");
                List<PdfPageLayout.Word> before = new ArrayList<>(), after = new ArrayList<>();
                for (var word : layout.words) {
                    if (word.baseline() < layout.image.getMinY()) before.add(word);
                    else if (word.baseline() - word.height() > layout.image.getMaxY()) after.add(word);
                    else if (!(word.x() >= layout.image.getMinX() && word.right() <= layout.image.getMaxX()
                            && word.baseline()-word.height() >= layout.image.getMinY() && word.baseline() <= layout.image.getMaxY())) {
                        // Beside / crossing the crop: replacing this page once is safer than duplicating or dropping native words.
                        appendVisual(page, img, out); return;
                    }
                }
                appendNative(page, layout, before, out);
                appendVisual(page, crop(img, region), out);
                appendNative(page, layout, after, out);
            } else {
                var grid = PdfRuledTable.find(img);
                if (grid == null) appendNative(page, layout, layout.words, out);
                else appendNativeGrid(page, img, layout, grid, sx, sy, out);
            }
        } finally { img.flush(); }
    }

    private static boolean hasInkOutside(BufferedImage img, Rectangle r) {
        int right = r.x + r.width, bottom = r.y + r.height;
        return PdfRuledTable.hasInk(img, new Rectangle(0, 0, img.getWidth(), r.y))
                || PdfRuledTable.hasInk(img, new Rectangle(0, bottom, img.getWidth(), img.getHeight()-bottom))
                || PdfRuledTable.hasInk(img, new Rectangle(0, r.y, r.x, r.height))
                || PdfRuledTable.hasInk(img, new Rectangle(right, r.y, img.getWidth()-right, r.height));
    }

    private static Rectangle pixels(Rectangle2D r, double sx, double sy) {
        int x = (int)Math.floor(r.getMinX()*sx), y = (int)Math.floor(r.getMinY()*sy);
        return new Rectangle(x,y,(int)Math.ceil(r.getMaxX()*sx)-x,(int)Math.ceil(r.getMaxY()*sy)-y);
    }
    private static BufferedImage crop(BufferedImage img, Rectangle r) {
        return img.getSubimage(r.x, r.y, r.width, r.height);
    }
    private static boolean legible(String text) {
        return text.codePoints().noneMatch(c -> c == 0xfffd || Character.getType(c) == Character.PRIVATE_USE
                || (Character.isISOControl(c) && !Character.isWhitespace(c)));
    }
    private static void appendNative(int page, PdfPageLayout layout, List<PdfPageLayout.Word> words, List<Block> out) {
        for (String text : layout.inReadingOrder(words)) if (!text.isBlank()) out.add(new Block(page, text, null));
    }

    private void appendVisual(int page, BufferedImage img, List<Block> out) throws IOException {
        var full = new Rectangle(0,0,img.getWidth(),img.getHeight());
        if (!PdfRuledTable.hasInk(img, full)) return;
        var grid = PdfRuledTable.find(img);
        if (grid == null) { appendOcrText(page, img, full, out); return; }
        // Include antialiased outlines in the table crop, not in the neighbouring text OCR calls.
        Rectangle table = grid.bounds(); table.grow(3,3); table = table.intersection(full);
        var left = new Rectangle(0,table.y,table.x,table.height);
        var right = new Rectangle(table.x + table.width,table.y,img.getWidth()-table.x-table.width,table.height);
        if (PdfRuledTable.hasInk(img,left) || PdfRuledTable.hasInk(img,right)) throw new IOException("Table with adjacent visual content; review original");
        appendOcrText(page, img, new Rectangle(0,0,img.getWidth(),table.y), out);
        appendModelGrid(page, crop(img, table), grid, out);
        int bottom = table.y + table.height;
        appendOcrText(page, img, new Rectangle(0,bottom,img.getWidth(),img.getHeight()-bottom), out);
    }

    private void appendOcrText(int page, BufferedImage img, Rectangle area, List<Block> out) throws IOException {
        if (area.isEmpty() || !PdfRuledTable.hasInk(img, area)) return;
        if (PdfRuledTable.ambiguousColumns(img, area)) throw new IOException("Ambiguous scanned columns or unruled table; review original");
        String text = recognize(crop(img,area), "OCR:");
        if (text.contains("<fcel>") || text.stripLeading().startsWith("<table") || text.lines().anyMatch(l -> l.matches("\\s*\\|?\\s*:?-{3,}:?\\s*\\|.*"))) {
            throw new IOException("Unverified table structure outside a detected grid; review original");
        }
        out.add(new Block(page, text, null));
    }

    private void appendNativeGrid(int page, BufferedImage img, PdfPageLayout layout, PdfRuledTable grid,
                                  double sx, double sy, List<Block> out) throws IOException {
        int nr = grid.ys().size()-1, nc = grid.xs().size()-1;
        List<List<PdfPageLayout.Word>> cells = new ArrayList<>(nr*nc);
        for (int i=0; i<nr*nc; i++) cells.add(new ArrayList<>());
        List<PdfPageLayout.Word> before = new ArrayList<>(), after = new ArrayList<>();
        boolean reliable = true;
        for (var word : layout.words) {
            int row = interval(grid.ys(),word.midY()*sy), col = interval(grid.xs(),word.midX()*sx);
            if (row < 0) { (word.midY()*sy < grid.ys().get(0) ? before : after).add(word); continue; }
            if (col < 0) throw new IOException("Table with adjacent text; review original");
            if (word.x()*sx < grid.xs().get(col) || word.right()*sx > grid.xs().get(col+1)
                    || (word.baseline()-word.height())*sy < grid.ys().get(row) || word.baseline()*sy > grid.ys().get(row+1)) reliable=false;
            cells.get(row*nc+col).add(word);
        }
        List<List<String>> rows = new ArrayList<>();
        for (int r=0; r<nr; r++) {
            List<String> row = new ArrayList<>(); rows.add(row);
            for (int c=0; c<nc; c++) {
                String text = PdfPageLayout.cellText(cells.get(r*nc+c)); row.add(text);
                if (text.isEmpty()) {
                    var interior = new Rectangle(grid.xs().get(c)+3, grid.ys().get(r)+3,
                            grid.xs().get(c+1)-grid.xs().get(c)-5, grid.ys().get(r+1)-grid.ys().get(r)-5);
                    if (PdfRuledTable.hasInk(img, interior)) reliable=false;
                }
            }
        }
        appendNative(page, layout, before, out);
        if (reliable) appendRows(page, rows, false, out);
        else appendModelGrid(page, crop(img,grid.bounds()), grid, out);
        appendNative(page, layout, after, out);
    }
    private static int interval(List<Integer> edges, double value) {
        int i = Collections.binarySearch(edges, (int)Math.floor(value));
        i = i >= 0 ? i : -i-2;
        return i >= edges.size()-1 ? -1 : i;
    }
    private void appendModelGrid(int page, BufferedImage region, PdfRuledTable grid, List<Block> out) throws IOException {
        String raw = recognize(region, "Table Recognition:");
        appendRows(page, grid.parseModelRows(raw), raw.stripLeading().startsWith("|"), out);
    }
    private static void appendRows(int page, List<List<String>> rows, boolean explicitHeader, List<Block> out) throws IOException {
        // A visually first row is NOT necessarily a semantic header. Repeat its literal cells, never invent labels/units.
        String first = (explicitHeader ? "表头 " : "首行 ") + labelled(rows.get(0));
        if (first.length() > 8192) throw new IOException("Table first row exceeds text budget");
        int count = 0;
        for (int r=1; r<rows.size(); r++) {
            var anchor = rows.get(r).stream().filter(s -> !s.isBlank()).findFirst();
            if (anchor.isPresent()) { out.add(new Block(page, first + "\nR"+(r+1)+" " + labelled(rows.get(r)), anchor.get())); count++; }
        }
        if (count == 0) {
            String anchor = rows.get(0).stream().filter(s -> !s.isBlank()).findFirst().orElseThrow(() -> new IOException("Table has no readable cells"));
            out.add(new Block(page,first,anchor));
        }
    }
    private static String labelled(List<String> cells) {
        var line = new StringJoiner(" | ");
        for (int c=0; c<cells.size(); c++) line.add("C"+(c+1)+"="+cells.get(c));
        return line.toString();
    }

    private String recognize(BufferedImage image, String prompt) throws IOException {
        if (url.isBlank() || model.isBlank() || key.isBlank()) throw new IOException("Hosted OCR endpoint, model and API key are required");
        URI endpoint;
        try { endpoint = URI.create(url); } catch (IllegalArgumentException e) { throw new IOException("Invalid hosted OCR endpoint"); }
        if (!("https".equalsIgnoreCase(endpoint.getScheme()) || ("http".equalsIgnoreCase(endpoint.getScheme()) && "127.0.0.1".equals(endpoint.getHost())))) throw new IOException("Hosted OCR requires HTTPS or localhost");
        var bytes = new ByteArrayOutputStream();
        if (!ImageIO.write(image,"png",bytes)) throw new IOException("PNG encoder unavailable");
        var parts=List.of(Map.of("type","image_url","image_url",Map.of("url","data:image/png;base64,"+Base64.getEncoder().encodeToString(bytes.toByteArray()))),Map.of("type","text","text",prompt));
        var body=Map.of("model",model,"messages",List.of(Map.of("role","user","content",parts)),"stream",false);
        try {
            String raw=http.post().uri(endpoint).headers(h->h.setBearerAuth(key)).contentType(MediaType.APPLICATION_JSON).bodyValue(body).retrieve().bodyToMono(String.class).block(Duration.ofSeconds(60));
            if (raw == null) throw new IOException("Hosted OCR returned no response");
            var choice=json.readTree(raw).path("choices").path(0);
            if (!"stop".equals(choice.path("finish_reason").asText("stop"))) throw new IOException("Incomplete hosted OCR response");
            var value=choice.path("message").path("content");
            if (!value.isTextual() || value.asText().isBlank() || !legible(value.asText())) throw new IOException("Hosted OCR returned no readable text");
            return value.asText().strip();
        } catch (RuntimeException ex) { throw new IOException("Hosted OCR request failed", ex); }
    }
}
