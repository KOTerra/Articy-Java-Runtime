package com.articy.runtime.json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A small recursive-descent JSON reader producing {@link JsonNode} trees.
 *
 * <p>Deliberately uses nothing beyond {@code String}, {@code StringBuilder} and the collection
 * classes so it survives the ahead-of-time class-library subset used by the console and Xbox/UWP
 * builds. It accepts standard JSON and additionally tolerates a leading UTF-8 byte-order mark,
 * because articy's exporter emits one.
 */
final class JsonReader {

    private final String src;
    private int pos;

    private JsonReader(String src) {
        this.src = src;
    }

    static JsonNode parse(String text) throws JsonException {
        if (text == null) {
            throw new JsonException("No JSON input");
        }
        JsonReader reader = new JsonReader(text);
        reader.skipBom();
        reader.skipWhitespace();
        JsonNode node = reader.readValue();
        reader.skipWhitespace();
        if (reader.pos < reader.src.length()) {
            throw reader.error("Trailing content after JSON value");
        }
        return node;
    }

    private void skipBom() {
        if (!src.isEmpty() && src.charAt(0) == '\uFEFF') {
            pos = 1;
        }
    }

    private void skipWhitespace() {
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                pos++;
            } else {
                break;
            }
        }
    }

    private JsonNode readValue() throws JsonException {
        if (pos >= src.length()) {
            throw error("Unexpected end of JSON input");
        }
        char c = src.charAt(pos);
        switch (c) {
            case '{':
                return readObject();
            case '[':
                return readArray();
            case '"':
                return JsonNode.string(readString());
            case 't':
                expect("true");
                return JsonNode.bool(true);
            case 'f':
                expect("false");
                return JsonNode.bool(false);
            case 'n':
                expect("null");
                return JsonNode.nullNode();
            default:
                return readNumber();
        }
    }

    private JsonNode readObject() throws JsonException {
        pos++; // consume '{'
        Map<String, JsonNode> fields = new LinkedHashMap<String, JsonNode>();
        skipWhitespace();
        if (peek() == '}') {
            pos++;
            return JsonNode.object(fields);
        }
        while (true) {
            skipWhitespace();
            if (peek() != '"') {
                throw error("Expected a field name");
            }
            String name = readString();
            skipWhitespace();
            if (peek() != ':') {
                throw error("Expected ':' after field name '" + name + "'");
            }
            pos++;
            skipWhitespace();
            fields.put(name, readValue());
            skipWhitespace();
            char c = peek();
            if (c == ',') {
                pos++;
                continue;
            }
            if (c == '}') {
                pos++;
                return JsonNode.object(fields);
            }
            throw error("Expected ',' or '}' in object");
        }
    }

    private JsonNode readArray() throws JsonException {
        pos++; // consume '['
        List<JsonNode> items = new ArrayList<JsonNode>();
        skipWhitespace();
        if (peek() == ']') {
            pos++;
            return JsonNode.array(items);
        }
        while (true) {
            skipWhitespace();
            items.add(readValue());
            skipWhitespace();
            char c = peek();
            if (c == ',') {
                pos++;
                continue;
            }
            if (c == ']') {
                pos++;
                return JsonNode.array(items);
            }
            throw error("Expected ',' or ']' in array");
        }
    }

    private String readString() throws JsonException {
        pos++; // consume opening quote
        StringBuilder sb = new StringBuilder();
        while (true) {
            if (pos >= src.length()) {
                throw error("Unterminated string");
            }
            char c = src.charAt(pos++);
            if (c == '"') {
                return sb.toString();
            }
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            if (pos >= src.length()) {
                throw error("Unterminated escape sequence");
            }
            char esc = src.charAt(pos++);
            switch (esc) {
                case '"': sb.append('"'); break;
                case '\\': sb.append('\\'); break;
                case '/': sb.append('/'); break;
                case 'b': sb.append('\b'); break;
                case 'f': sb.append('\f'); break;
                case 'n': sb.append('\n'); break;
                case 'r': sb.append('\r'); break;
                case 't': sb.append('\t'); break;
                case 'u': {
                    if (pos + 4 > src.length()) {
                        throw error("Truncated unicode escape");
                    }
                    String hex = src.substring(pos, pos + 4);
                    pos += 4;
                    try {
                        sb.append((char) Integer.parseInt(hex, 16));
                    } catch (NumberFormatException e) {
                        throw error("Invalid unicode escape '\\u" + hex + "'");
                    }
                    break;
                }
                default:
                    throw error("Invalid escape '\\" + esc + "'");
            }
        }
    }

    private JsonNode readNumber() throws JsonException {
        int start = pos;
        if (peek() == '-' || peek() == '+') {
            pos++;
        }
        boolean fractional = false;
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if (c >= '0' && c <= '9') {
                pos++;
            } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                fractional = true;
                pos++;
            } else {
                break;
            }
        }
        String text = src.substring(start, pos);
        if (text.isEmpty()) {
            throw error("Expected a JSON value");
        }
        if (!fractional) {
            try {
                // Parsed as a long rather than a double: articy ids are 64-bit and routinely exceed
                // the 53 bits a double can hold exactly, so widening them would corrupt them.
                return JsonNode.integralNumber(Long.parseLong(text));
            } catch (NumberFormatException overflow) {
                // Falls through to the double path for integers too large even for a long.
            }
        }
        try {
            return JsonNode.decimalNumber(Double.parseDouble(text));
        } catch (NumberFormatException e) {
            throw error("Invalid number '" + text + "'");
        }
    }

    private char peek() {
        return pos < src.length() ? src.charAt(pos) : '\0';
    }

    private void expect(String literal) throws JsonException {
        if (!src.startsWith(literal, pos)) {
            throw error("Expected '" + literal + "'");
        }
        pos += literal.length();
    }

    /** Builds an error carrying a line/column, which matters when hand-editing an export. */
    private JsonException error(String message) {
        int line = 1;
        int column = 1;
        int limit = Math.min(pos, src.length());
        for (int i = 0; i < limit; i++) {
            if (src.charAt(i) == '\n') {
                line++;
                column = 1;
            } else {
                column++;
            }
        }
        return new JsonException(message + " (line " + line + ", column " + column + ")");
    }
}
