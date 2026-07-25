package com.articy.runtime.logic;

import java.util.ArrayList;
import java.util.List;

/**
 * Literal- and comment-aware lexer used by {@link ExpressoEngine} to split a raw Expresso script
 * into {@link Segment}s before any regex rewriting is applied. Rewriting only ever touches
 * {@link Kind#CODE} segments, so string literals and comments are never corrupted.
 *
 * <p>Recognised constructs:
 * <ul>
 *   <li>Double-quoted strings {@code "..."} with backslash escapes.</li>
 *   <li>Single-quoted strings {@code '...'} with backslash escapes.</li>
 *   <li>Line comments {@code // ...} to end-of-line.</li>
 *   <li>Block comments {@code /* ... *}{@code /}.</li>
 * </ul>
 */
public final class ScriptTokenizer {

    public enum Kind { CODE, STRING, COMMENT }

    public static final class Segment {
        public final Kind kind;
        public final String text;

        public Segment(Kind kind, String text) {
            this.kind = kind;
            this.text = text;
        }
    }

    private ScriptTokenizer() {
    }

    public static List<Segment> tokenize(String script) {
        List<Segment> segments = new ArrayList<Segment>();
        if (script == null) {
            return segments;
        }
        int n = script.length();
        int i = 0;
        StringBuilder code = new StringBuilder();
        while (i < n) {
            char c = script.charAt(i);

            // Line comment
            if (c == '/' && i + 1 < n && script.charAt(i + 1) == '/') {
                flushCode(segments, code);
                int start = i;
                i += 2;
                while (i < n && script.charAt(i) != '\n') {
                    i++;
                }
                segments.add(new Segment(Kind.COMMENT, script.substring(start, i)));
                continue;
            }

            // Block comment
            if (c == '/' && i + 1 < n && script.charAt(i + 1) == '*') {
                flushCode(segments, code);
                int start = i;
                i += 2;
                while (i + 1 < n && !(script.charAt(i) == '*' && script.charAt(i + 1) == '/')) {
                    i++;
                }
                i = Math.min(i + 2, n); // consume closing */ (or run to EOF if unterminated)
                segments.add(new Segment(Kind.COMMENT, script.substring(start, i)));
                continue;
            }

            // String literal (double or single quoted)
            if (c == '"' || c == '\'') {
                flushCode(segments, code);
                char quote = c;
                int start = i;
                i++;
                while (i < n) {
                    char d = script.charAt(i);
                    if (d == '\\' && i + 1 < n) {
                        i += 2;
                        continue;
                    }
                    if (d == quote) {
                        i++;
                        break;
                    }
                    i++;
                }
                segments.add(new Segment(Kind.STRING, script.substring(start, i)));
                continue;
            }

            code.append(c);
            i++;
        }
        flushCode(segments, code);
        return segments;
    }

    private static void flushCode(List<Segment> segments, StringBuilder code) {
        if (code.length() > 0) {
            segments.add(new Segment(Kind.CODE, code.toString()));
            code.setLength(0);
        }
    }
}
