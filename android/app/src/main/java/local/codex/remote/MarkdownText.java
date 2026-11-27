package local.codex.remote;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.net.Uri;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.LineBackgroundSpan;
import android.text.style.QuoteSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.text.style.URLSpan;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.TextView;
import android.widget.Toast;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class MarkdownText {
    private static final int MAX_FORMATTED_LENGTH = 64_000;
    private static final int MAX_INLINE_LOOKAHEAD = 2_048;
    private static final int MAX_TABLE_ROWS = 80;
    private static final Pattern FENCE = Pattern.compile("^[ ]{0,3}(`{3,}|~{3,})(.*)$");
    private static final Pattern HEADING = Pattern.compile("^[ ]{0,3}(#{1,6})[ \\t]+(.+)$");
    private static final Pattern LIST = Pattern.compile("^([ \\t]{0,12})([-*+]|[0-9]{1,9}[.)])[ \\t]+(.*)$");
    private static final Pattern TABLE_RULE = Pattern.compile(":?-{3,}:?");
    private static final String ESCAPABLE = "\\`*_{}[]()#+-.!~<>|";
    private static final String INLINE_MARKERS = "\\`*_[<~!";

    private MarkdownText() {}

    static CharSequence format(String source) {
        if (source.isEmpty() || source.length() > MAX_FORMATTED_LENGTH) return source;
        char first = source.charAt(0);
        if ("#>-+*.~".indexOf(first) < 0 && !Character.isWhitespace(first) && !Character.isDigit(first) &&
            source.indexOf('\n') < 0 &&
            source.indexOf('\r') < 0 && source.chars().noneMatch(character -> INLINE_MARKERS.indexOf(character) >= 0)) return source;

        String[] lines = source.split("\\r\\n|[\\n\\r]", -1);
        SpannableStringBuilder text = new SpannableStringBuilder();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            Matcher opening = FENCE.matcher(line);
            if (opening.matches() && (opening.group(1).charAt(0) != '`' || !opening.group(2).contains("`"))) {
                String fence = opening.group(1);
                int end = i + 1;
                while (end < lines.length && !fenceEnd(lines[end], fence)) end++;
                if (end > i + 1) appendCodeBlock(text, lines, i + 1, end);
                else if (end == lines.length) text.append(line);
                i = end;
            } else {
                List<String> headers = i + 2 < lines.length && lines[i + 1].indexOf('|') >= 0
                    ? tableCells(line) : Collections.emptyList();
                if (tableHead(headers, i + 1 < lines.length ? lines[i + 1] : "")) {
                    List<List<String>> rows = tableRows(lines, i + 2, headers.size());
                    if (!rows.isEmpty()) {
                        i++;
                        for (int row = 0; row < rows.size(); row++) {
                            i++;
                            appendTableRow(text, headers, rows.get(row));
                            if (i + 1 < lines.length) text.append('\n');
                            if (row + 1 < rows.size()) text.append('\n');
                        }
                        continue;
                    }
                }
                appendLine(text, line);
            }
            if (i + 1 < lines.length) text.append('\n');
        }
        return text.length() == 0 ? source : text;
    }

    private static boolean fenceEnd(String line, String fence) {
        Matcher closing = FENCE.matcher(line);
        return closing.matches() && closing.group(1).startsWith(fence) && closing.group(2).trim().isEmpty();
    }

    private static void appendCodeBlock(SpannableStringBuilder text, String[] lines, int first, int end) {
        int start = text.length();
        for (int i = first; i < end; i++) {
            if (i > first) text.append('\n');
            text.append(lines[i]);
        }
        if (text.length() == start) return;
        span(text, start, new TypefaceSpan("monospace"));
        span(text, start, new RelativeSizeSpan(0.93f));
        span(text, start, new ForegroundColorSpan(Ui.CODE));
        span(text, start, new LeadingMarginSpan.Standard(dp(12)));
        span(text, start, new BlockBackground());
    }

    private static void appendLine(SpannableStringBuilder text, String line) {
        int start = text.length();
        Matcher heading = HEADING.matcher(line);
        Matcher list = LIST.matcher(line);
        if (heading.matches()) {
            inline(text, headingBody(heading.group(2)), true, 0);
            span(text, start, new StyleSpan(Typeface.BOLD));
            int level = heading.group(1).length();
            span(text, start, new RelativeSizeSpan(level == 1 ? 1.29f : level == 2 ? 1.16f : 1.07f));
        } else if (isRule(line)) {
            text.append('\u200b');
            span(text, start, new Rule());
        } else if (list.matches()) {
            appendList(text, list, start);
        } else if (leadingTrim(line).startsWith(">")) {
            String quote = leadingTrim(line);
            int depth = 0;
            while (quote.startsWith(">") && depth < 4) {
                quote = leadingTrim(quote.substring(1));
                depth++;
            }
            inline(text, quote, true, 0);
            span(text, start, new ForegroundColorSpan(Ui.MUTED));
            span(text, start, new QuoteSpan(Ui.ACCENT));
            span(text, start, new LeadingMarginSpan.Standard(dp(9 + (depth - 1) * 12)));
        } else {
            inline(text, line, true, 0);
        }
    }

    private static boolean isRule(String line) {
        int start = 0;
        while (start < line.length() && start < 4 && line.charAt(start) == ' ') start++;
        if (start == 4 || line.length() - start < 3) return false;
        char marker = line.charAt(start);
        if (marker != '-' && marker != '*' && marker != '_') return false;
        int marks = 0;
        for (int i = start; i < line.length(); i++) {
            char current = line.charAt(i);
            if (current == marker) marks++;
            else if (current != ' ' && current != '\t') return false;
        }
        return marks >= 3;
    }

    private static String leadingTrim(String value) {
        int start = 0;
        while (start < value.length() && Character.isWhitespace(value.charAt(start))) start++;
        return value.substring(start);
    }

    private static String headingBody(String source) {
        String text = source.trim();
        int suffix = text.length();
        while (suffix > 0 && text.charAt(suffix - 1) == '#') suffix--;
        return suffix > 0 && suffix < text.length() && Character.isWhitespace(text.charAt(suffix - 1))
            ? text.substring(0, suffix).trim() : text;
    }

    private static void appendList(SpannableStringBuilder text, Matcher list, int start) {
        String marker = list.group(2);
        String value = list.group(3);
        boolean ordered = Character.isDigit(marker.charAt(0));
        if (!ordered && (value.startsWith("[ ] ") || value.startsWith("[x] ") || value.startsWith("[X] "))) {
            marker = value.charAt(1) == ' ' ? "☐" : "☑";
            value = value.substring(4);
        } else if (!ordered) {
            marker = "•";
        }
        text.append(marker).append("  ");
        span(text, start, new ForegroundColorSpan(Ui.MUTED));
        inline(text, value, true, 0);
        int indent = list.group(1).replace("\t", "   ").length() * 4;
        span(text, start, new LeadingMarginSpan.Standard(dp(indent), dp(indent + 18)));
    }

    private static List<String> tableCells(String raw) {
        if (raw.indexOf('|') < 0) return Collections.emptyList();
        String line = raw.trim();
        int start = line.startsWith("|") ? 1 : 0;
        int end = line.endsWith("|") && !escaped(line, line.length() - 1) ? line.length() - 1 : line.length();
        if (end <= start) return Collections.emptyList();
        List<String> cells = new ArrayList<>();
        int code = 0;
        for (int i = start; i < end; i++) {
            char character = line.charAt(i);
            if (character == '`' && !escaped(line, i)) {
                int width = run(line, i, '`');
                if (code == width) code = 0;
                else if (code == 0) code = width;
                i += width - 1;
            } else if (character == '|' && code == 0 && !escaped(line, i)) {
                cells.add(line.substring(start, i).trim());
                if (cells.size() >= 12) return Collections.emptyList();
                start = i + 1;
            }
        }
        cells.add(line.substring(start, end).trim());
        return cells;
    }

    private static boolean tableHead(List<String> headers, String delimiter) {
        if (headers.size() < 2 || headers.stream().mapToInt(String::length).sum() > 160) return false;
        List<String> alignment = tableCells(delimiter);
        if (alignment.size() != headers.size()) return false;
        return alignment.stream().allMatch(cell -> TABLE_RULE.matcher(cell).matches());
    }

    private static List<List<String>> tableRows(String[] lines, int start, int columns) {
        List<List<String>> rows = new ArrayList<>();
        for (int i = start; i < lines.length; i++) {
            List<String> row = tableCells(lines[i]);
            if (row.size() != columns) break;
            if (rows.size() == MAX_TABLE_ROWS) return Collections.emptyList();
            rows.add(row);
        }
        return rows;
    }

    private static void appendTableRow(SpannableStringBuilder text, List<String> headers, List<String> cells) {
        int row = text.length();
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) text.append('\n');
            int label = text.length();
            inline(text, headers.get(i), false, 0);
            span(text, label, new StyleSpan(Typeface.BOLD));
            span(text, label, new ForegroundColorSpan(Ui.MUTED));
            text.append("  ");
            inline(text, cells.get(i), true, 0);
        }
        span(text, row, new LeadingMarginSpan.Standard(dp(10)));
        span(text, row, new BlockBackground());
    }

    private static void inline(SpannableStringBuilder text, String source, boolean links, int depth) {
        int cursor = 0;
        while (cursor < source.length()) {
            char character = source.charAt(cursor);
            if (INLINE_MARKERS.indexOf(character) < 0) {
                int end = cursor + 1;
                while (end < source.length() && INLINE_MARKERS.indexOf(source.charAt(end)) < 0) end++;
                text.append(source, cursor, end);
                cursor = end;
            } else if (character == '\\' && cursor + 1 < source.length() && ESCAPABLE.indexOf(source.charAt(cursor + 1)) >= 0) {
                text.append(source.charAt(cursor + 1));
                cursor += 2;
            } else if (character == '`') {
                int length = run(source, cursor, character);
                int end = cursor + length;
                int closing = end;
                int limit = Math.min(source.length(), end + MAX_INLINE_LOOKAHEAD);
                while (closing < limit) {
                    closing = find(source, '`', closing, limit);
                    if (closing < 0) break;
                    int nextLength = run(source, closing, character);
                    if (nextLength == length) break;
                    closing += nextLength;
                }
                if (closing > end && closing < limit) {
                    int from = text.length();
                    if (source.charAt(end) == ' ' && source.charAt(closing - 1) == ' '
                        && !source.substring(end, closing).trim().isEmpty()) {
                        end++;
                        text.append(source, end, closing - 1);
                    } else {
                        text.append(source, end, closing);
                    }
                    span(text, from, new TypefaceSpan("monospace"));
                    span(text, from, new ForegroundColorSpan(Ui.CODE));
                    span(text, from, new BackgroundColorSpan(Ui.CARD));
                    cursor = closing + length;
                } else {
                    text.append(source, cursor, end);
                    cursor = end;
                }
            } else {
                Link link = links ? linkAt(source, cursor) : null;
                if (link != null) {
                    int from = text.length();
                    inline(text, link.label, false, depth + 1);
                    span(text, from, new WebLink(link.url));
                    cursor = link.end;
                    continue;
                }
                int mark = character == '*' || character == '_' || character == '~' ? run(source, cursor, character) : 0;
                int end = cursor + mark;
                if (depth < 4 && mark > 0 && mark <= 3 && (character != '~' || mark == 2) &&
                    end < source.length() && !Character.isWhitespace(source.charAt(end)) &&
                    (character != '_' || cursor == 0 || !Character.isLetterOrDigit(source.charAt(cursor - 1)))) {
                    int closing = emphasisEnd(source, character, mark, end);
                    if (closing > end) {
                        int from = text.length();
                        inline(text, source.substring(end, closing), links, depth + 1);
                        span(text, from, character == '~' ? new StrikethroughSpan() : new StyleSpan(
                            mark == 3 ? Typeface.BOLD_ITALIC : mark == 2 ? Typeface.BOLD : Typeface.ITALIC));
                        cursor = closing + mark;
                        continue;
                    }
                }
                end = cursor + Math.max(1, mark);
                text.append(source, cursor, end);
                cursor = end;
            }
        }
    }

    private static int emphasisEnd(String value, char character, int length, int start) {
        int end = start;
        int limit = Math.min(value.length(), start + MAX_INLINE_LOOKAHEAD);
        while (end < limit) {
            end = find(value, character, end, limit);
            if (end < 0) return -1;
            int mark = run(value, end, character);
            int following = end + mark;
            if (end > start && mark >= length && mark <= 3 && !escaped(value, end) &&
                !Character.isWhitespace(value.charAt(end - 1)) &&
                (character != '_' || following == value.length() || !Character.isLetterOrDigit(value.charAt(following)))) {
                return following - length;
            }
            end = following;
        }
        return -1;
    }

    private static int find(String value, char character, int from, int limit) {
        for (int index = from; index < limit; index++) if (value.charAt(index) == character) return index;
        return -1;
    }

    private static int run(String value, int from, char character) {
        int end = from + 1;
        while (end < value.length() && value.charAt(end) == character) end++;
        return end - from;
    }

    private static boolean escaped(String value, int index) {
        int count = 0;
        while (index > 0 && value.charAt(--index) == '\\') count++;
        return (count & 1) != 0;
    }

    private record Link(String label, String url, int end) {}

    private static Link linkAt(String value, int start) {
        if (value.charAt(start) == '<') {
            if (!value.regionMatches(true, start + 1, "http", 0, 4)) return null;
            int end = find(value, '>', start + 1, Math.min(value.length(), start + MAX_INLINE_LOOKAHEAD));
            if (end > start + 1) {
                String url = value.substring(start + 1, end);
                if (webUrl(url)) return new Link(url, url, end + 1);
            }
            return null;
        }
        if (value.charAt(start) != '[' || start > 0 && value.charAt(start - 1) == '!') return null;
        int labelEnd = find(value, ']', start + 1, Math.min(value.length() - 1, start + 241));
        if (labelEnd <= start + 1 || value.charAt(labelEnd + 1) != '(' || escaped(value, labelEnd)) return null;
        int urlStart = labelEnd + 2;
        int depth = 0;
        boolean angle = urlStart < value.length() && value.charAt(urlStart) == '<';
        if (angle) urlStart++;
        for (int end = urlStart; end < Math.min(value.length(), urlStart + MAX_INLINE_LOOKAHEAD); end++) {
            char character = value.charAt(end);
            boolean closing = angle ? character == '>' && end + 1 < value.length() && value.charAt(end + 1) == ')'
                : character == ')' && depth == 0;
            if (closing) {
                String url = value.substring(urlStart, end);
                return webUrl(url) ? new Link(value.substring(start + 1, labelEnd), url, end + (angle ? 2 : 1)) : null;
            }
            if (!angle && character == '(') depth++;
            if (!angle && character == ')') depth--;
        }
        return null;
    }

    private static boolean webUrl(String url) {
        if (!url.regionMatches(true, 0, "https://", 0, 8) && !url.regionMatches(true, 0, "http://", 0, 7)) return false;
        try {
            URI parsed = new URI(url);
            return parsed.getHost() != null && parsed.getRawUserInfo() == null;
        } catch (URISyntaxException invalid) {
            return false;
        }
    }

    private static int dp(int value) {
        return Math.round(value * Resources.getSystem().getDisplayMetrics().density);
    }

    private static void span(SpannableStringBuilder text, int start, Object span) {
        if (text.length() > start) text.setSpan(span, start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private static class BlockBackground implements LineBackgroundSpan {
        @Override public void drawBackground(Canvas canvas, Paint paint, int left, int right, int top, int baseline,
                int bottom, CharSequence text, int start, int end, int line) {
            int color = paint.getColor();
            paint.setColor(Ui.CARD);
            canvas.drawRect(left, top, right, bottom, paint);
            paint.setColor(color);
        }
    }

    private static final class Rule implements LineBackgroundSpan {
        @Override public void drawBackground(Canvas canvas, Paint paint, int left, int right, int top, int baseline,
                int bottom, CharSequence text, int start, int end, int line) {
            int color = paint.getColor();
            paint.setColor(Ui.LINE);
            int middle = (top + bottom) / 2;
            canvas.drawRect(left, middle, right, middle + Math.max(1, dp(1)), paint);
            paint.setColor(color);
        }
    }

    private static final class WebLink extends URLSpan {
        WebLink(String url) { super(url); }

        @Override public void updateDrawState(TextPaint paint) {
            paint.setColor(Ui.ACCENT);
            paint.setUnderlineText(true);
        }

        @Override public void onClick(View view) {
            try {
                Intent open = new Intent(Intent.ACTION_VIEW, Uri.parse(getURL())).addCategory(Intent.CATEGORY_BROWSABLE);
                view.getContext().startActivity(open);
            } catch (ActivityNotFoundException | SecurityException error) {
                Toast.makeText(view.getContext(), "无法打开此链接", Toast.LENGTH_SHORT).show();
            }
        }
    }

    static void enableLinks(TextView view) {
        int slop = ViewConfiguration.get(view.getContext()).getScaledTouchSlop();
        view.setOnTouchListener(new View.OnTouchListener() {
            private WebLink down;
            private float x;
            private float y;

            @Override public boolean onTouch(View ignored, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> {
                        x = event.getX();
                        y = event.getY();
                        down = linkUnder(view, x, y);
                    }
                    case MotionEvent.ACTION_MOVE -> {
                        if (Math.abs(event.getX() - x) > slop || Math.abs(event.getY() - y) > slop) down = null;
                    }
                    case MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> down = null;
                    case MotionEvent.ACTION_UP -> {
                        WebLink pressed = down;
                        down = null;
                        if (pressed != null && event.getEventTime() - event.getDownTime() < ViewConfiguration.getLongPressTimeout()
                            && pressed == linkUnder(view, event.getX(), event.getY())) {
                            MotionEvent cancel = MotionEvent.obtain(event);
                            cancel.setAction(MotionEvent.ACTION_CANCEL);
                            view.onTouchEvent(cancel);
                            cancel.recycle();
                            pressed.onClick(view);
                            return true;
                        }
                    }
                    default -> {}
                }
                return false;
            }
        });
    }

    private static WebLink linkUnder(TextView view, float x, float y) {
        if (!(view.getText() instanceof Spanned text)) return null;
        Layout layout = view.getLayout();
        if (layout == null) return null;
        float horizontal = x - view.getTotalPaddingLeft() + view.getScrollX();
        float vertical = y - view.getTotalPaddingTop() + view.getScrollY();
        if (vertical < 0 || vertical >= layout.getHeight()) return null;
        int line = layout.getLineForVertical((int) vertical);
        if (horizontal < layout.getLineLeft(line) || horizontal > layout.getLineRight(line)) return null;
        int at = layout.getOffsetForHorizontal(line, horizontal);
        WebLink[] links = text.getSpans(at, at, WebLink.class);
        return links.length == 0 ? null : links[0];
    }
}
