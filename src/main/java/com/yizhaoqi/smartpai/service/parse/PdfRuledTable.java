package com.yizhaoqi.smartpai.service.parse;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/** One axis-aligned, closed, continuous dark grid. Not a general table/layout detector. Pixel coordinates local to the supplied image. */
record PdfRuledTable(List<Integer> xs, List<Integer> ys) {
    private static final int MAX_ROWS = 256, MAX_COLS = 48;
    private static final Pattern OTSL = Pattern.compile("<(fcel|ecel|nl)>");
    private record Rule(int left, int right, List<Integer> levels) {}

    static PdfRuledTable find(BufferedImage img) throws IOException {
        int width = img.getWidth(), height = img.getHeight(), minimum = Math.max(36, width / 5);
        List<Rule> rules = new ArrayList<>();
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width;) {
                while (x < width && !dark(img, x, y)) x++;
                int start = x;
                while (x < width && dark(img, x, y)) x++;
                if (x - start < minimum) continue;
                Rule match = null;
                for (Rule rule : rules) if (Math.abs(rule.left - start) <= 2 && Math.abs(rule.right - x + 1) <= 2) { match = rule; break; }
                if (match == null) {
                    if (rules.size() >= 256) throw new IOException("Too many distinct PDF ruling lines; review original");
                    match = new Rule(start, x - 1, new ArrayList<>()); rules.add(match);
                }
                match.levels.add(y);
            }
        }
        PdfRuledTable found = null;
        for (Rule rule : rules) {
            var ys = centers(rule.levels); if (ys.size() < 3) continue;
            int top = ys.get(0), bottom = ys.get(ys.size() - 1);
            List<Integer> vertical = new ArrayList<>();
            for (int x = rule.left; x <= rule.right; x++) {
                if (continuous(img, x, top, bottom, true)) vertical.add(x);
            }
            var xs = centers(vertical);
            if (xs.size() < 2 || xs.get(0) - rule.left > 3 || rule.right - xs.get(xs.size()-1) > 3) continue;
            if (ys.size() > MAX_ROWS + 1 || xs.size() > MAX_COLS + 1) throw new IOException("PDF grid exceeds table budget");
            // A partial divider is evidence of a span/broken grid, not permission to merge or shift cells.
            for (int i = 1; i < ys.size(); i++) for (int x = rule.left + 4; x < rule.right - 3; x++) {
                if (!near(xs, x) && continuous(img, x, ys.get(i-1), ys.get(i), true)) throw unsupported();
            }
            for (int i = 1; i < xs.size(); i++) for (int y = top + 4; y < bottom - 3; y++) {
                if (!near(ys, y) && continuous(img, y, xs.get(i-1), xs.get(i), false)) throw unsupported();
            }
            if (xs.size() < 3) continue;
            if (found != null) throw new IOException("Multiple PDF grids in one region; review original");
            found = new PdfRuledTable(xs, ys);
        }
        return found;
    }

    private static boolean near(List<Integer> lines, int value) {
        int i = Collections.binarySearch(lines, value);
        if (i >= 0) return true;
        int next = -i - 1;
        return (next < lines.size() && lines.get(next) - value <= 3) || (next > 0 && value - lines.get(next-1) <= 3);
    }
    private static boolean continuous(BufferedImage img, int fixed, int from, int to, boolean vertical) {
        for (int i = from; i <= to; i++) if (!(vertical ? dark(img, fixed, i) : dark(img, i, fixed))) return false;
        return true;
    }
    private static List<Integer> centers(List<Integer> coordinates) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < coordinates.size();) {
            int first = coordinates.get(i), last = first;
            while (++i < coordinates.size() && coordinates.get(i) == last + 1) last++;
            out.add((first + last) / 2);
        }
        return out;
    }
    // Caller renders GRAY (one band); subimages retain the same pixel model.
    private static boolean dark(BufferedImage img, int x, int y) { return img.getRaster().getSample(x, y, 0) < 135; }
    static boolean hasInk(BufferedImage img, Rectangle r) {
        for (int y = r.y; y < r.y + r.height; y++) for (int x = r.x; x < r.x + r.width; x++) {
            if (img.getRaster().getSample(x, y, 0) < 245) return true;
        }
        return false;
    }
    /** Repeated ink bands on BOTH sides of an empty central strip can be columns OR a wireless table.
     * Without region/type evidence, neither row-first nor column-first transcription is safe. */
    static boolean ambiguousColumns(BufferedImage img, Rectangle area) {
        if (area.width < 120 || area.height < 32) return false;
        int a = area.x + area.width * 46 / 100, b = area.x + area.width * 54 / 100;
        boolean active = false, left = false, right = false, middle = false;
        int pairedBands = 0;
        for (int y = area.y; y <= area.y + area.height; y++) {
            boolean hasLeft = false, hasRight = false, hasMiddle = false;
            if (y < area.y + area.height) {
                for (int x = area.x; x < area.x + area.width; x++) {
                    if (!dark(img, x, y)) continue;
                    if (x < a) hasLeft = true; else if (x >= b) hasRight = true; else hasMiddle = true;
                    if (hasLeft && hasRight && hasMiddle) break;
                }
            }
            if (hasLeft || hasRight || hasMiddle) {
                active = true; left |= hasLeft; right |= hasRight; middle |= hasMiddle;
            } else if (active) {
                if (left && right && !middle) { if (++pairedBands >= 3) return true; }
                else pairedBands = 0;
                active = left = right = middle = false;
            }
        }
        return false;
    }

    Rectangle bounds() {
        return new Rectangle(xs.get(0), ys.get(0), xs.get(xs.size()-1) - xs.get(0) + 1, ys.get(ys.size()-1) - ys.get(0) + 1);
    }

    /** Accept only simple OTSL or a pipe table with an explicit Markdown header separator. No repair/padding. */
    List<List<String>> parseModelRows(String raw) throws IOException {
        String text = raw.strip(); List<List<String>> rows = new ArrayList<>();
        if (text.startsWith("|")) {
            var lines = text.lines().map(String::strip).toList();
            if (lines.size() != ys.size() || lines.size() < 3) throw unsupported();
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (!line.startsWith("|") || !line.endsWith("|") || line.length() < 2 || line.contains("\\|")) throw unsupported();
                var cells = Arrays.stream(line.substring(1, line.length()-1).split("\\|", -1)).map(String::strip).toList();
                if (cells.size() != xs.size()-1) throw unsupported();
                if (i == 1) { if (cells.stream().anyMatch(c -> !c.matches(":?-{3,}:?"))) throw unsupported(); }
                else rows.add(cells);
            }
        } else {
            var matcher = OTSL.matcher(text); String token = null; int end = 0; List<String> row = new ArrayList<>();
            while (matcher.find()) {
                acceptToken(token, text.substring(end, matcher.start()), rows, row);
                token = matcher.group(1); end = matcher.end();
            }
            acceptToken(token, text.substring(end), rows, row);
            if (!row.isEmpty()) rows.add(List.copyOf(row)); // final <nl> optional
        }
        if (rows.size() != ys.size()-1 || rows.stream().anyMatch(r -> r.size() != xs.size()-1)) throw unsupported();
        return rows;
    }
    private void acceptToken(String token, String payload, List<List<String>> rows, List<String> row) throws IOException {
        String value = payload.strip();
        if (token == null) { if (!value.isEmpty()) throw unsupported(); return; }
        if ("nl".equals(token)) {
            if (!value.isEmpty() || row.size() != xs.size()-1 || rows.size() >= ys.size()-1) throw unsupported();
            rows.add(List.copyOf(row)); row.clear();
        } else {
            if (row.size() >= xs.size()-1 || value.contains("<") || value.contains(">") || ("ecel".equals(token) != value.isEmpty())) throw unsupported();
            row.add(value);
        }
    }
    private static IOException unsupported() { return new IOException("Unsupported or inconsistent PDF table grid/cell spans; review original"); }
}
