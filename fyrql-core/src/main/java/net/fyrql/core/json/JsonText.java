/*
 * Copyright 2026 the FyrQL authors
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * This Source Code Form is "Incompatible With Secondary Licenses", as
 * defined by the Mozilla Public License, v. 2.0.
 */

package net.fyrql.core.json;

import net.fyrql.core.value.ConversionException;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * JSON text as DuckDB 1.5.6 reads it. Besides standard JSON it takes a
 * comma before {@code ]} and <code>}</code>, and {@code NaN} and
 * {@code Infinity} in any case, also as {@code nan} and {@code inf} and
 * after a minus sign, as numbers; whitespace is the space, tab, line feed
 * and carriage return. Text that is not JSON fails with the message of
 * DuckDB, which names the byte of the UTF-8 text where reading stopped.
 * <p>
 * Minimized text has no whitespace and no comma before a closing bracket.
 * Its strings are written anew by {@link JsonWriter#quote}. Whole numbers
 * stay as they are written, but {@code -0} becomes {@code 0}; other
 * numbers are written as the double they read as by
 * {@link JsonWriter#formatDouble}, unless they overflow it. {@code NaN}
 * and the infinities stay as they are written, and so do duplicate keys.
 * <p>
 * A parsed document is a tree of Java objects: an object is a
 * {@link Members}, an array a {@code List}, a string a {@code String}, a
 * number a {@link JsonNumber}, {@code true} and {@code false} a
 * {@code Boolean}, and {@code null} is {@link #NULL}.
 */
public final class JsonText {

    /** JSON {@code null} in a parsed document. */
    public static final Object NULL = new Object() {
        @Override
        public String toString() {
            return "null";
        }
    };

    /** The members of a JSON object in their order, duplicate keys included. */
    public record Members(List<String> keys, List<Object> values) {
    }

    /** A JSON number as it is written, also {@code NaN} or an infinity. */
    public record JsonNumber(String text) {

        /** Tells whether the number is written without a fraction and an exponent. */
        public boolean whole() {
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if ((c < '0' || c > '9') && (c != '-' || i > 0)) {
                    return false;
                }
            }
            return true;
        }

        /** Returns the double the number reads as. */
        public double toDouble() {
            String lower = text.toLowerCase(Locale.ROOT);
            boolean negative = lower.startsWith("-");
            String unsigned = negative ? lower.substring(1) : lower;
            if (unsigned.startsWith("nan")) {
                return Double.NaN;
            }
            if (unsigned.startsWith("inf")) {
                return negative ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
            }
            return Double.parseDouble(text);
        }
    }

    private JsonText() {
    }

    /**
     * Checks that a text is JSON and returns it as it is.
     *
     * @throws ConversionException if it is not
     */
    public static String check(String text) {
        new Scanner(text, null, false).document();
        return text;
    }

    /** Tells whether a text is JSON. */
    public static boolean valid(String text) {
        try {
            check(text);
            return true;
        } catch (ConversionException e) {
            return false;
        }
    }

    /**
     * Returns the minimized form of a JSON text; see the class description.
     *
     * @throws ConversionException if the text is not JSON
     */
    public static String minify(String text) {
        StringBuilder b = new StringBuilder(text.length());
        new Scanner(text, b, false).document();
        return b.toString();
    }

    /**
     * Parses a JSON text into a tree; see the class description.
     *
     * @throws ConversionException if the text is not JSON
     */
    public static Object parse(String text) {
        return new Scanner(text, null, true).document();
    }

    /** Returns the minimized text of a parsed value; see the class description. */
    public static String toText(Object value) {
        StringBuilder b = new StringBuilder();
        toText(value, b);
        return b.toString();
    }

    private static void toText(Object value, StringBuilder b) {
        switch (value) {
            case Members m -> {
                b.append('{');
                for (int i = 0; i < m.keys().size(); i++) {
                    b.append(i > 0 ? "," : "");
                    JsonWriter.quote(m.keys().get(i), b);
                    b.append(':');
                    toText(m.values().get(i), b);
                }
                b.append('}');
            }
            case List<?> l -> {
                b.append('[');
                for (int i = 0; i < l.size(); i++) {
                    b.append(i > 0 ? "," : "");
                    toText(l.get(i), b);
                }
                b.append(']');
            }
            case String s -> JsonWriter.quote(s, b);
            case JsonNumber n -> b.append(minify(n.text()));
            default -> b.append(value);
        }
    }

    /**
     * Returns the text of the value at a path, as it stands in a JSON text,
     * or {@code null} if the path leads to no value; the first of equal keys
     * counts.
     *
     * @throws ConversionException if the text is not JSON
     */
    static String find(String text, JsonPath path) {
        Scanner s = new Scanner(text, null, false);
        s.document();
        s.pos = 0;
        if (!s.walk(path)) {
            return null;
        }
        int start = s.pos;
        s.value();
        return text.substring(start, s.pos);
    }

    /**
     * Returns the minimized value at a path, as {@code ->} does, or
     * {@code null} if there is none.
     *
     * @throws ConversionException if the text is not JSON
     */
    public static String extract(String text, JsonPath path) {
        String v = find(text, path);
        return v == null ? null : minify(v);
    }

    /**
     * Returns the value at a path as text, as {@code ->>} does: a string
     * without its quotes and escapes, {@code null} for JSON {@code null} and
     * for no value, and any other value minimized.
     *
     * @throws ConversionException if the text is not JSON
     */
    public static String extractString(String text, JsonPath path) {
        String v = find(text, path);
        if (v == null || v.equals("null")) {
            return null;
        }
        return v.charAt(0) == '"' ? (String) parse(v) : minify(v);
    }

    /**
     * Tells whether a path leads to a value, also to JSON {@code null}.
     *
     * @throws ConversionException if the text is not JSON
     */
    public static boolean exists(String text, JsonPath path) {
        return find(text, path) != null;
    }

    /**
     * Returns the type of the value at a path as DuckDB names it:
     * {@code OBJECT}, {@code ARRAY}, {@code VARCHAR}, {@code BOOLEAN},
     * {@code NULL}, {@code UBIGINT} for a whole number from 0,
     * {@code BIGINT} for a negative one and {@code DOUBLE} for any other;
     * {@code null} if there is no value.
     *
     * @throws ConversionException if the text is not JSON
     */
    public static String type(String text, JsonPath path) {
        String v = find(text, path);
        if (v == null) {
            return null;
        }
        return switch (v.charAt(0)) {
            case '{' -> "OBJECT";
            case '[' -> "ARRAY";
            case '"' -> "VARCHAR";
            case 't', 'f' -> "BOOLEAN";
            default -> {
                if (v.equals("null")) {
                    yield "NULL";
                }
                if (!new JsonNumber(v).whole()) {
                    yield "DOUBLE";
                }
                BigInteger i = new BigInteger(v);
                if (i.signum() >= 0) {
                    yield i.bitLength() <= 64 ? "UBIGINT" : "DOUBLE";
                }
                yield i.bitLength() < 64 ? "BIGINT" : "DOUBLE";
            }
        };
    }

    /**
     * Returns the number of elements of the array at a path, 0 for any
     * other value, {@code null} for no value.
     *
     * @throws ConversionException if the text is not JSON
     */
    public static Long arrayLength(String text, JsonPath path) {
        String v = find(text, path);
        if (v == null) {
            return null;
        }
        return v.charAt(0) == '[' ? (long) ((List<?>) parse(v)).size() : 0L;
    }

    /**
     * Returns the keys of the object at a path in order, also equal ones,
     * none for any other value, {@code null} for no value.
     *
     * @throws ConversionException if the text is not JSON
     */
    public static List<String> keys(String text, JsonPath path) {
        String v = find(text, path);
        if (v == null) {
            return null;
        }
        return v.charAt(0) == '{' ? ((Members) parse(v)).keys() : List.of();
    }

    /** Reads a document, while it writes its minimized form or builds its tree if asked to. */
    private static final class Scanner {

        private final String text;
        private final int length;
        private final StringBuilder out;
        private final boolean build;
        int pos;

        Scanner(String text, StringBuilder out, boolean build) {
            this.text = text;
            this.length = text.length();
            this.out = out;
            this.build = build;
        }

        Object document() {
            if (length == 0) {
                throw error(0, "input length is 0");
            }
            Object v = value();
            space();
            if (pos < length) {
                throw error(pos, "unexpected content after document");
            }
            return v;
        }

        /** Reads a value; containers are kept on a stack rather than in recursive calls, so any depth reads. */
        private Object value() {
            ArrayDeque<Frame> open = new ArrayDeque<>();
            while (true) {
                space();
                char c = peek();
                Object v;
                if (c == '{' || c == '[') {
                    pos++;
                    emit(c);
                    Frame f = new Frame(c == '{', build);
                    open.push(f);
                    space();
                    if (peek() != f.close()) {
                        if (f.object) {
                            key(f);
                        }
                        continue;
                    }
                    pos++;
                    emit(f.close());
                    open.pop();
                    v = f.value();
                } else {
                    v = scalar(c);
                }
                while (true) {
                    Frame top = open.peek();
                    if (top == null) {
                        return v;
                    }
                    top.add(v);
                    space();
                    char d = peek();
                    if (d == ',') {
                        pos++;
                        space();
                        if (peek() != top.close()) {
                            emit(',');
                            if (top.object) {
                                key(top);
                            }
                            break;
                        }
                        d = top.close();
                    }
                    if (d != top.close()) {
                        throw unexpected();
                    }
                    pos++;
                    emit(d);
                    open.pop();
                    v = top.value();
                }
            }
        }

        private void key(Frame f) {
            space();
            if (peek() != '"') {
                throw unexpected();
            }
            f.key = string(build || out != null);
            space();
            if (peek() != ':') {
                throw unexpected();
            }
            pos++;
            emit(':');
        }

        private Object scalar(char c) {
            switch (c) {
                case '"':
                    return string(build || out != null);
                case 't':
                    return literal("true", Boolean.TRUE);
                case 'f':
                    return literal("false", Boolean.FALSE);
                case 'n':
                    return pos + 1 < length && text.charAt(pos + 1) == 'u' ? literal("null", NULL) : word();
                case 'N', 'i', 'I':
                    return word();
                case '-':
                    return pos + 1 < length && "nNiI".indexOf(text.charAt(pos + 1)) >= 0 ? word() : number();
                default:
                    if (c >= '0' && c <= '9') {
                        return number();
                    }
                    throw unexpected();
            }
        }

        private Object literal(String word, Object value) {
            int start = pos;
            for (int i = 0; i < word.length(); i++) {
                if (pos >= length) {
                    throw error(pos, "unexpected end of data");
                }
                if (text.charAt(pos) != word.charAt(i)) {
                    throw error(start, "invalid literal");
                }
                pos++;
            }
            emit(word);
            return value;
        }

        /** Reads {@code NaN} or an infinity, in any case, after an optional minus sign. */
        private Object word() {
            int start = pos;
            if (text.charAt(pos) == '-') {
                pos++;
            }
            boolean nan = Character.toLowerCase(peek()) == 'n';
            matchIgnoringCase(nan ? "nan" : "inf", start);
            if (!nan && pos < length && Character.toLowerCase(text.charAt(pos)) == 'i') {
                matchIgnoringCase("inity", start);
            }
            String raw = text.substring(start, pos);
            emit(raw);
            return build ? new JsonNumber(raw) : null;
        }

        private void matchIgnoringCase(String word, int start) {
            for (int i = 0; i < word.length(); i++) {
                if (pos >= length) {
                    throw error(pos, "unexpected end of data");
                }
                if (Character.toLowerCase(text.charAt(pos)) != word.charAt(i)) {
                    throw error(start, "invalid literal");
                }
                pos++;
            }
        }

        private Object number() {
            int start = pos;
            if (text.charAt(pos) == '-') {
                pos++;
            }
            char c = peek();
            if (c == '0') {
                pos++;
                if (pos < length && isDigit(text.charAt(pos))) {
                    throw error(start, "number with leading zero is not allowed");
                }
            } else if (isDigit(c)) {
                digits();
            } else {
                throw unexpected();
            }
            boolean whole = true;
            if (pos < length && text.charAt(pos) == '.') {
                pos++;
                whole = false;
                if (!isDigit(peek())) {
                    throw unexpected();
                }
                digits();
            }
            if (pos < length && (text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
                pos++;
                whole = false;
                char sign = peek();
                if (sign == '+' || sign == '-') {
                    pos++;
                }
                if (!isDigit(peek())) {
                    throw unexpected();
                }
                digits();
            }
            String raw = text.substring(start, pos);
            if (out != null) {
                if (whole) {
                    out.append(raw.equals("-0") ? "0" : raw);
                } else {
                    double d = Double.parseDouble(raw);
                    out.append(Double.isInfinite(d) ? raw : JsonWriter.formatDouble(d));
                }
            }
            return build ? new JsonNumber(raw) : null;
        }

        private void digits() {
            while (pos < length && isDigit(text.charAt(pos))) {
                pos++;
            }
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }

        /** Reads a string at its opening quote and returns its content if asked to, else {@code null}. */
        private String string(boolean content) {
            pos++;
            StringBuilder b = content ? new StringBuilder() : null;
            while (true) {
                if (pos >= length) {
                    throw error(pos, "unexpected end of data");
                }
                char c = text.charAt(pos);
                if (c == '"') {
                    pos++;
                    break;
                }
                if (c < 0x20) {
                    throw error(pos, "unexpected control character in string");
                }
                if (c != '\\') {
                    if (b != null) {
                        b.append(c);
                    }
                    pos++;
                    continue;
                }
                int escape = pos++;
                if (pos >= length) {
                    throw error(pos, "unexpected end of data");
                }
                char e = text.charAt(pos);
                char decoded = switch (e) {
                    case '"', '\\', '/' -> e;
                    case 'b' -> '\b';
                    case 'f' -> '\f';
                    case 'n' -> '\n';
                    case 'r' -> '\r';
                    case 't' -> '\t';
                    case 'u' -> 0;
                    default -> throw error(pos, "invalid escaped character in string");
                };
                if (e == 'u') {
                    int u = hex(escape);
                    if (u >= 0xDC00 && u <= 0xDFFF) {
                        throw error(escape, "invalid high surrogate in string");
                    }
                    if (u >= 0xD800 && u <= 0xDBFF) {
                        int next = pos + 1;
                        if (next + 1 >= length || text.charAt(next) != '\\' || text.charAt(next + 1) != 'u') {
                            throw error(next, "no low surrogate in string");
                        }
                        pos = next + 1;
                        int low = hex(next);
                        if (low < 0xDC00 || low > 0xDFFF) {
                            throw error(next, "no low surrogate in string");
                        }
                        if (b != null) {
                            b.append((char) u);
                        }
                        decoded = (char) low;
                    } else {
                        decoded = (char) u;
                    }
                }
                if (b != null) {
                    b.append(decoded);
                }
                pos++;
            }
            String result = b == null ? null : b.toString();
            if (out != null) {
                JsonWriter.quote(result, out);
            }
            return result;
        }

        /**
         * Moves from the value at {@code pos} of a checked document to the
         * value at a path, and tells whether there is one.
         */
        boolean walk(JsonPath path) {
            for (JsonPath.Step step : path.steps()) {
                space();
                char c = text.charAt(pos);
                if (c == '{') {
                    String key = switch (step) {
                        case JsonPath.Key k -> k.key();
                        case JsonPath.Token t -> JsonPath.pointerKey(t.text());
                        case JsonPath.Index i -> null;
                    };
                    if (key == null || !member(key)) {
                        return false;
                    }
                } else if (c == '[') {
                    long index = switch (step) {
                        case JsonPath.Index i -> i.index();
                        case JsonPath.Token t -> JsonPath.pointerIndex(t.text());
                        case JsonPath.Key k -> -1;
                    };
                    boolean fromEnd = step instanceof JsonPath.Index;
                    if (!fromEnd && index < 0 || index == Long.MIN_VALUE || !element(index)) {
                        return false;
                    }
                } else {
                    return false;
                }
            }
            space();
            return true;
        }

        /** Moves from an object to the value of its first member with a key, and tells whether there is one. */
        private boolean member(String key) {
            pos++;
            space();
            if (text.charAt(pos) == '}') {
                return false;
            }
            while (true) {
                space();
                String k = string(true);
                space();
                pos++;
                space();
                if (k.equals(key)) {
                    return true;
                }
                value();
                space();
                if (text.charAt(pos) != ',') {
                    return false;
                }
                pos++;
                space();
                if (text.charAt(pos) == '}') {
                    return false;
                }
            }
        }

        /** Moves from an array to its element at an index, negative from the end, and tells whether there is one. */
        private boolean element(long index) {
            int open = pos;
            if (index < 0) {
                index += elements();
                pos = open;
                if (index < 0) {
                    return false;
                }
            }
            pos++;
            space();
            if (text.charAt(pos) == ']') {
                return false;
            }
            for (long i = 0; ; i++) {
                space();
                if (i == index) {
                    return true;
                }
                value();
                space();
                if (text.charAt(pos) != ',') {
                    return false;
                }
                pos++;
                space();
                if (text.charAt(pos) == ']') {
                    return false;
                }
            }
        }

        /** Counts the elements of the array at {@code pos} and moves past it. */
        private long elements() {
            pos++;
            space();
            long n = 0;
            while (text.charAt(pos) != ']') {
                value();
                n++;
                space();
                if (text.charAt(pos) == ',') {
                    pos++;
                    space();
                }
            }
            pos++;
            return n;
        }

        /** Reads the four hexadecimal digits after {@code \}{@code u} at {@code pos} and moves to the last one. */
        private int hex(int escape) {
            if (pos + 4 >= length) {
                throw error(escape, "invalid escaped sequence in string");
            }
            int u = 0;
            for (int i = 1; i <= 4; i++) {
                int d = Character.digit(text.charAt(pos + i), 16);
                if (d < 0) {
                    throw error(escape, "invalid escaped sequence in string");
                }
                u = u * 16 + d;
            }
            pos += 4;
            return u;
        }

        private void space() {
            while (pos < length) {
                char c = text.charAt(pos);
                if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
                    return;
                }
                pos++;
            }
        }

        private char peek() {
            if (pos >= length) {
                throw error(pos, "unexpected end of data");
            }
            return text.charAt(pos);
        }

        private void emit(char c) {
            if (out != null) {
                out.append(c);
            }
        }

        private void emit(String s) {
            if (out != null) {
                out.append(s);
            }
        }

        private ConversionException unexpected() {
            return error(pos, "unexpected character");
        }

        private ConversionException error(int at, String reason) {
            return new ConversionException("Malformed JSON at byte " + utf8Length(text, at) + " of input: " + reason
                    + ".  Input: \"" + (length > 50 ? text.substring(0, 47) + "..." : text) + "\"");
        }
    }

    /** The number of bytes of the first characters of a string in UTF-8. */
    static int utf8Length(String s, int end) {
        int n = 0;
        for (int i = 0; i < end; i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                n++;
            } else if (c < 0x800) {
                n += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < end && Character.isLowSurrogate(s.charAt(i + 1))) {
                n += 4;
                i++;
            } else {
                n += 3;
            }
        }
        return n;
    }

    /** An object or array being read, with its members so far if the tree is built. */
    private static final class Frame {

        final boolean object;
        final List<String> keys;
        final List<Object> values;
        String key;

        Frame(boolean object, boolean build) {
            this.object = object;
            this.keys = build && object ? new ArrayList<>() : null;
            this.values = build ? new ArrayList<>() : null;
        }

        char close() {
            return object ? '}' : ']';
        }

        void add(Object v) {
            if (values != null) {
                if (object) {
                    keys.add(key);
                }
                values.add(v);
            }
        }

        Object value() {
            if (values == null) {
                return null;
            }
            return object ? new Members(keys, values) : values;
        }
    }
}
