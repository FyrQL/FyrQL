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

import java.util.ArrayList;
import java.util.List;

/**
 * A path into a JSON value, as DuckDB 1.5.6 reads it. A text that starts
 * with {@code $} is a path of steps: {@code .key}, which runs to the next
 * {@code .} or {@code [} and may hold spaces, {@code ."key"} with
 * backslash escapes, {@code [n]}, {@code [-n]} and {@code [#-n]}, the last
 * two counting from the end. A text that starts with {@code /} is a JSON
 * Pointer, whose tokens are keys of objects and indexes of arrays. Any
 * other text is one key, and the empty text the whole value; a number is
 * an index, negative from the end. Wildcards are not supported.
 */
public final class JsonPath {

    /** The whole value. */
    public static final JsonPath ROOT = new JsonPath(List.of());

    /** A step of a path. */
    sealed interface Step permits Key, Index, Token {
    }

    /** The member of an object with a key. */
    record Key(String key) implements Step {
    }

    /** The element of an array at an index, from the start or, for a negative index, from the end. */
    record Index(long index) implements Step {
    }

    /** A token of a JSON Pointer: a key of an object, or an index of an array if it is a number. */
    record Token(String text) implements Step {
    }

    private final List<Step> steps;

    private JsonPath(List<Step> steps) {
        this.steps = List.copyOf(steps);
    }

    List<Step> steps() {
        return steps;
    }

    /** Returns the path of an index, negative from the end. */
    public static JsonPath index(long index) {
        return new JsonPath(List.of(new Index(index)));
    }

    /**
     * Reads a path; see the class description.
     *
     * @throws IllegalArgumentException with the message of DuckDB if the text is no path
     */
    public static JsonPath parse(String path) {
        if (path.isEmpty()) {
            return ROOT;
        }
        if (path.charAt(0) == '/') {
            return pointer(path);
        }
        if (path.charAt(0) != '$') {
            return new JsonPath(List.of(new Key(path)));
        }
        List<Step> steps = new ArrayList<>();
        int i = 1;
        int n = path.length();
        while (i < n) {
            char c = path.charAt(i);
            if (c == '.') {
                int j = i + 1;
                if (j < n && path.charAt(j) == '"') {
                    StringBuilder key = new StringBuilder();
                    int k = j + 1;
                    while (k < n && path.charAt(k) != '"') {
                        if (path.charAt(k) == '\\' && k + 1 < n) {
                            k++;
                        }
                        key.append(path.charAt(k++));
                    }
                    if (k >= n || key.isEmpty()) {
                        throw error(path, i);
                    }
                    steps.add(new Key(key.toString()));
                    i = k + 1;
                } else {
                    if (j < n && (path.charAt(j) == '*' || path.charAt(j) == '.')) {
                        throw wildcard(path);
                    }
                    int k = j;
                    while (k < n && path.charAt(k) != '.' && path.charAt(k) != '[') {
                        k++;
                    }
                    if (k == j) {
                        throw error(path, i);
                    }
                    steps.add(new Key(path.substring(j, k)));
                    i = k;
                }
            } else if (c == '[') {
                int close = path.indexOf(']', i);
                if (close < 0) {
                    throw error(path, i);
                }
                String inner = path.substring(i + 1, close);
                if (inner.equals("*")) {
                    throw wildcard(path);
                }
                if (inner.startsWith("#")) {
                    String rest = inner.substring(1);
                    if (rest.isEmpty()) {
                        // One past the last element.
                        steps.add(new Index(Long.MIN_VALUE));
                    } else if (rest.matches("-[0-9]+")) {
                        long fromEnd = number(rest.substring(1), path, close);
                        // As DuckDB: #-0 is the first element.
                        steps.add(new Index(fromEnd == 0 ? 0 : -fromEnd));
                    } else {
                        throw error(path, i + 1);
                    }
                } else if (inner.matches("-?[0-9]+")) {
                    boolean negative = inner.startsWith("-");
                    long value = number(negative ? inner.substring(1) : inner, path, close);
                    steps.add(new Index(negative ? -value : value));
                } else {
                    throw error(path, i);
                }
                i = close + 1;
            } else {
                throw error(path, i);
            }
        }
        return new JsonPath(steps);
    }

    private static long number(String digits, String path, int close) {
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException e) {
            throw error(path, close);
        }
    }

    private static JsonPath pointer(String path) {
        List<Step> steps = new ArrayList<>();
        for (String token : path.substring(1).split("/", -1)) {
            steps.add(new Token(token));
        }
        return new JsonPath(steps);
    }

    private static IllegalArgumentException error(String path, int at) {
        return new IllegalArgumentException("JSON path error near '" + path.substring(at) + "'");
    }

    private static IllegalArgumentException wildcard(String path) {
        return new IllegalArgumentException("Not supported: the wildcard in the JSON path '" + path + "'");
    }

    /**
     * The key a JSON Pointer token stands for, with {@code ~1} for {@code /}
     * and {@code ~0} for {@code ~}, or {@code null} if it has another
     * {@code ~}, which matches nothing.
     */
    static String pointerKey(String token) {
        if (token.indexOf('~') < 0) {
            return token;
        }
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c != '~') {
                b.append(c);
            } else if (i + 1 < token.length() && (token.charAt(i + 1) == '0' || token.charAt(i + 1) == '1')) {
                b.append(token.charAt(++i) == '0' ? '~' : '/');
            } else {
                return null;
            }
        }
        return b.toString();
    }

    /** The index a JSON Pointer token stands for in an array, or -1 if it is none: digits without a leading 0. */
    static long pointerIndex(String token) {
        if (token.isEmpty() || token.length() > 18 || token.length() > 1 && token.charAt(0) == '0') {
            return -1;
        }
        for (int i = 0; i < token.length(); i++) {
            if (token.charAt(i) < '0' || token.charAt(i) > '9') {
                return -1;
            }
        }
        return Long.parseLong(token);
    }
}
