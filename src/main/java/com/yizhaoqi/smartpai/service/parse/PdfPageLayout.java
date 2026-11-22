package com.yizhaoqi.smartpai.service.parse;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.awt.geom.Rectangle2D;
import java.io.IOException;
import java.util.*;

/** Crop-relative, top-left PDF points. Region routing is only for horizontal, unrotated pages. */
final class PdfPageLayout extends PDFTextStripper {
    record Word(String text, double x, double right, double baseline, double height) {
        double midX() { return (x + right) / 2; }
        double midY() { return baseline - height / 2; }
    }
    final List<Word> words = new ArrayList<>();
    String plain;
    Rectangle2D image;
    boolean complexImages, rotatedText, paintedPath;
    private final PDRectangle crop;

    PdfPageLayout(PDDocument doc, int page) throws IOException {
        crop = doc.getPage(page - 1).getCropBox();
        setSortByPosition(true); setShouldSeparateByBeads(false);
        setStartPage(page); setEndPage(page);
        plain = getText(doc).strip();
    }

    @Override protected void processOperator(Operator op, List<COSBase> args) throws IOException {
        switch (op.getName()) {
            case "S", "s", "B", "B*", "b", "b*", "f", "f*" -> paintedPath = true;
            case "BI" -> complexImages = true; // Inline / tiled scans: render once rather than guessing crops.
            case "Do" -> {
                if (!args.isEmpty() && args.get(0) instanceof COSName name && getResources() != null
                        && getResources().isImageXObject(name)) {
                    var m = getGraphicsState().getCurrentTransformationMatrix();
                    var bounds = m.createAffineTransform().createTransformedShape(new Rectangle2D.Double(0, 0, 1, 1)).getBounds2D();
                    var rect = new Rectangle2D.Double(bounds.getMinX() - crop.getLowerLeftX(), crop.getUpperRightY() - bounds.getMaxY(),
                            bounds.getWidth(), bounds.getHeight()).createIntersection(new Rectangle2D.Double(0, 0, crop.getWidth(), crop.getHeight()));
                    // Avoid sending a native page merely because it contains a small logo.
                    if (rect.getWidth() >= crop.getWidth() * .22 && rect.getHeight() >= crop.getHeight() * .06) {
                        if (image != null || m.getShearX() != 0 || m.getShearY() != 0) complexImages = true;
                        image = rect;
                    }
                }
            }
            default -> { }
        }
        super.processOperator(op, args);
    }

    @Override protected void writeString(String text, List<TextPosition> positions) throws IOException {
        super.writeString(text, positions);
        if (positions.isEmpty() || text.isBlank()) return;
        var first = positions.get(0); double right = first.getX();
        for (var pos : positions) {
            rotatedText |= pos.getDir() != 0;
            right = Math.max(right, pos.getX() + pos.getWidth());
        }
        words.add(new Word(text, first.getX(), right, first.getY(), first.getHeight()));
    }

    /** Clear central gutter shared by at least two lines on both sides. Never infer columns on scans. */
    List<String> inReadingOrder(List<Word> source) {
        var rows = lines(source); List<String> result = new ArrayList<>();
        var band = new ArrayList<List<Word>>(); boolean hasColumns = false;
        for (var line : rows) {
            if (line.stream().anyMatch(w -> w.right() > crop.getWidth() * .47 && w.x() < crop.getWidth() * .53)) {
                hasColumns |= emitBand(band, result); band.clear(); result.add(join(line));
            } else band.add(line);
        }
        hasColumns |= emitBand(band, result);
        if (!hasColumns) {
            // Keep PDFBox paragraph breaks and intra-line whitespace on the common native-text path.
            return List.of(source == words ? plain : String.join("\n", rows.stream().map(PdfPageLayout::join).toList()));
        }
        return result;
    }

    private boolean emitBand(List<List<Word>> band, List<String> out) {
        if (band.isEmpty()) return false;
        List<String> left = new ArrayList<>(), right = new ArrayList<>();
        double leftTop = Double.POSITIVE_INFINITY, rightTop = Double.POSITIVE_INFINITY;
        double leftBottom = Double.NEGATIVE_INFINITY, rightBottom = Double.NEGATIVE_INFINITY;
        for (var row : band) {
            var a = row.stream().filter(w -> w.midX() < crop.getWidth() / 2).toList();
            var b = row.stream().filter(w -> w.midX() >= crop.getWidth() / 2).toList();
            if (!a.isEmpty()) { left.add(join(a)); leftTop = Math.min(leftTop, a.get(0).baseline()); leftBottom = a.get(0).baseline(); }
            if (!b.isEmpty()) { right.add(join(b)); rightTop = Math.min(rightTop, b.get(0).baseline()); rightBottom = b.get(0).baseline(); }

        }
        if (left.size() >= 2 && right.size() >= 2 && Math.max(leftTop, rightTop) < Math.min(leftBottom, rightBottom)) {
            out.add(String.join("\n", left)); out.add(String.join("\n", right));
            return true;
        }
        out.add(String.join("\n", band.stream().map(PdfPageLayout::join).toList()));
        return false;
    }

    static String cellText(List<Word> words) {
        return String.join(" ", lines(words).stream().map(PdfPageLayout::join).toList());
    }
    private static List<List<Word>> lines(List<Word> source) {
        var sorted = new ArrayList<>(source); sorted.sort(Comparator.comparingDouble(Word::baseline));
        List<List<Word>> rows = new ArrayList<>(); List<Word> row = null;
        for (var w : sorted) {
            if (row == null || w.baseline() - row.get(0).baseline() > Math.max(1, w.height() * .35)) {
                row = new ArrayList<>(); rows.add(row);
            }
            row.add(w);
        }
        rows.forEach(r -> r.sort(Comparator.comparingDouble(Word::x)));
        return rows;
    }
    private static String join(List<Word> words) {
        return String.join(" ", words.stream().map(Word::text).toList()).strip();
    }
}
