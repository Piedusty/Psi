package app.psi.reader;
import java.util.*;

/**
 * Lightweight zero-dependency JSON parser/serializer that also supports
 * lenient JS object-literal mode for parsing SvelteKit hydration payloads.
 */
public final class Json {
    private final String src;
    private final boolean jsLiteral;
    private int pos;

    private Json(String src, boolean jsLiteral) {
        this.src = src == null ? "" : src;
        this.jsLiteral = jsLiteral;
    }

    public static Object parse(String text) {
        Json p = new Json(text, false);
        p.skipWs();
        Object val = p.readValue();
        p.skipWs();
        return val;
    }

    public static Object parseJsLiteral(String text) {
        Json p = new Json(text, true);
        p.skipWs();
        return p.readValue();
    }

    public static String stringify(Object value) {
        StringBuilder sb = new StringBuilder(256);
        writeJson(value, sb);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : Collections.emptyMap();
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asList(Object v) {
        return v instanceof List<?> l ? (List<Object>) l : Collections.emptyList();
    }

    public static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    public static String str(Map<String, Object> map, String key) {
        if (map == null) return "";
        Object v = map.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    public static int numInt(Object v, int fallback) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s) {
            try { return Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    public static long numLong(Object v, long fallback) {
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s) {
            try { return Long.parseLong(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    public static double numDouble(Object v, double fallback) {
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s) {
            try { return Double.parseDouble(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    public static boolean boolVal(Object v, boolean fallback) {
        if (v instanceof Boolean b) return b;
        return fallback;
    }

    public static Object path(Object root, Object... keys) {
        Object cur = root;
        for (Object k : keys) {
            if (cur == null) return null;
            if (k instanceof String s && cur instanceof Map<?, ?> m) {
                cur = m.get(s);
            } else if (k instanceof Integer idx && cur instanceof List<?> l) {
                cur = (idx >= 0 && idx < l.size()) ? l.get(idx) : null;
            } else {
                return null;
            }
        }
        return cur;
    }

    private static void writeJson(Object v, StringBuilder sb) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof Boolean || v instanceof Number) {
            sb.append(v);
        } else if (v instanceof String s) {
            writeEscapedString(s, sb);
        } else if (v instanceof Map<?, ?> map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                writeEscapedString(String.valueOf(e.getKey()), sb);
                sb.append(':');
                writeJson(e.getValue(), sb);
            }
            sb.append('}');
        } else if (v instanceof Iterable<?> list) {
            sb.append('[');
            boolean first = true;
            for (Object item : list) {
                if (!first) sb.append(',');
                first = false;
                writeJson(item, sb);
            }
            sb.append(']');
        } else {
            writeEscapedString(String.valueOf(v), sb);
        }
    }

    private static void writeEscapedString(String s, StringBuilder sb) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    private void skipWs() {
        while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) {
            pos++;
        }
    }

    private Object readValue() {
        skipWs();
        if (pos >= src.length()) return null;
        char c = src.charAt(pos);
        return switch (c) {
            case '{' -> readObject();
            case '[' -> readArray();
            case '"' -> readString('"');
            case '\'' -> jsLiteral ? readString('\'') : error("Unexpected single quote");
            default -> {
                if (c == '-' || (c >= '0' && c <= '9') || (jsLiteral && c == '.' && pos + 1 < src.length() && Character.isDigit(src.charAt(pos + 1)))) {
                    yield readNumber();
                }
                yield readKeywordOrIdent();
            }
        };
    }

    private Map<String, Object> readObject() {
        pos++; // skip {
        Map<String, Object> map = new LinkedHashMap<>();
        skipWs();
        if (pos < src.length() && src.charAt(pos) == '}') {
            pos++;
            return map;
        }
        while (pos < src.length()) {
            skipWs();
            if (pos < src.length() && src.charAt(pos) == '}') {
                pos++;
                break;
            }
            String key;
            char c = src.charAt(pos);
            if (c == '"') {
                key = readString('"');
            } else if (jsLiteral && c == '\'') {
                key = readString('\'');
            } else if (jsLiteral && isIdentStart(c)) {
                key = readIdentifier();
            } else {
                throw error("Expected object key");
            }
            skipWs();
            expect(':');
            Object val = readValue();
            map.put(key, val);
            skipWs();
            if (pos < src.length() && src.charAt(pos) == ',') {
                pos++;
            } else if (pos < src.length() && src.charAt(pos) == '}') {
                pos++;
                break;
            } else {
                break;
            }
        }
        return map;
    }

    private List<Object> readArray() {
        pos++; // skip [
        List<Object> list = new ArrayList<>();
        skipWs();
        if (pos < src.length() && src.charAt(pos) == ']') {
            pos++;
            return list;
        }
        while (pos < src.length()) {
            skipWs();
            if (pos < src.length() && src.charAt(pos) == ']') {
                pos++;
                break;
            }
            list.add(readValue());
            skipWs();
            if (pos < src.length() && src.charAt(pos) == ',') {
                pos++;
            } else if (pos < src.length() && src.charAt(pos) == ']') {
                pos++;
                break;
            } else {
                break;
            }
        }
        return list;
    }

    private String readString(char quote) {
        pos++; // skip opening quote
        StringBuilder sb = new StringBuilder();
        while (pos < src.length()) {
            char c = src.charAt(pos++);
            if (c == quote) return sb.toString();
            if (c == '\\' && pos < src.length()) {
                char esc = src.charAt(pos++);
                switch (esc) {
                    case '"', '\'', '\\', '/' -> sb.append(esc);
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (pos + 4 <= src.length()) {
                            String hex = src.substring(pos, pos + 4);
                            sb.append((char) Integer.parseInt(hex, 16));
                            pos += 4;
                        }
                    }
                    case 'x' -> {
                        if (jsLiteral && pos + 2 <= src.length()) {
                            String hex = src.substring(pos, pos + 2);
                            sb.append((char) Integer.parseInt(hex, 16));
                            pos += 2;
                        } else {
                            sb.append(esc);
                        }
                    }
                    default -> sb.append(esc);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private Number readNumber() {
        int start = pos;
        if (src.charAt(pos) == '-') pos++;
        boolean isFloat = false;
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if (c >= '0' && c <= '9') {
                pos++;
            } else if (c == '.' || c == 'e' || c == 'E' || ((c == '+' || c == '-') && pos > start && (src.charAt(pos - 1) == 'e' || src.charAt(pos - 1) == 'E'))) {
                isFloat = true;
                pos++;
            } else {
                break;
            }
        }
        String numStr = src.substring(start, pos);
        if (!isFloat) {
            try { return Long.parseLong(numStr); } catch (NumberFormatException ignored) {}
        }
        return Double.parseDouble(numStr);
    }

    private Object readKeywordOrIdent() {
        String ident = readIdentifier();
        return switch (ident) {
            case "true" -> Boolean.TRUE;
            case "false" -> Boolean.FALSE;
            case "null", "undefined" -> null;
            case "void" -> {
                if (jsLiteral) {
                    skipWs();
                    if (pos < src.length() && isIdentPart(src.charAt(pos))) {
                        while (pos < src.length() && isIdentPart(src.charAt(pos))) pos++;
                    }
                    yield null;
                }
                throw error("Unexpected token void");
            }
            default -> {
                if (jsLiteral && !ident.isEmpty()) {
                    // Handle new Date(...), Array(n), or SvelteKit hoisted variable references
                    skipWs();
                    if ("new".equals(ident)) {
                        if (pos < src.length() && isIdentStart(src.charAt(pos))) readIdentifier();
                        skipWs();
                        if (pos < src.length() && src.charAt(pos) == '(') skipParens();
                        yield null;
                    }
                    if ("Array".equals(ident) && pos < src.length() && src.charAt(pos) == '(') {
                        skipParens();
                        yield new ArrayList<>();
                    }
                    if (pos < src.length() && src.charAt(pos) == '(') {
                        skipParens();
                        yield null;
                    }
                    yield Map.of("$var", ident);
                }
                throw error("Unexpected token: " + ident);
            }
        };
    }

    private void skipParens() {
        if (pos >= src.length() || src.charAt(pos) != '(') return;
        int depth = 0;
        boolean inQ = false;
        char qCh = 0;
        while (pos < src.length()) {
            char ch = src.charAt(pos++);
            if (inQ) {
                if (ch == '\\' && pos < src.length()) { pos++; continue; }
                if (ch == qCh) inQ = false;
            } else {
                if (ch == '"' || ch == '\'') { inQ = true; qCh = ch; }
                else if (ch == '(') depth++;
                else if (ch == ')') {
                    depth--;
                    if (depth <= 0) break;
                }
            }
        }
    }

    private String readIdentifier() {
        int start = pos;
        while (pos < src.length()) {
            char c = src.charAt(pos);
            if (isIdentPart(c)) pos++;
            else break;
        }
        return src.substring(start, pos);
    }

    private static boolean isIdentStart(char c) {
        return Character.isLetter(c) || c == '_' || c == '$';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || (c >= '0' && c <= '9');
    }

    private void expect(char expected) {
        if (pos >= src.length() || src.charAt(pos) != expected) {
            throw error("Expected '" + expected + "'");
        }
        pos++;
    }

    private RuntimeException error(String msg) {
        int end = Math.min(src.length(), pos + 40);
        return new IllegalArgumentException(msg + " at " + pos + " near `" + src.substring(Math.min(pos, src.length()), end) + "`");
    }
}
