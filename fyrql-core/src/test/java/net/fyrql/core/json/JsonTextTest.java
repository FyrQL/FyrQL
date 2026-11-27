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

import net.fyrql.core.type.DataType;
import net.fyrql.core.value.ConversionException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** JSON text as DuckDB 1.5.6 reads, minimizes and writes it, with the values measured there. */
class JsonTextTest {

    private static String error(String text) {
        return assertThrows(ConversionException.class, () -> JsonText.check(text)).getMessage();
    }

    @Test
    void checkKeepsTheText() {
        String text = "  {\"a\" : 1 , \"b\":[ 1, 2 ]}  ";
        assertSame(text, JsonText.check(text));
        assertEquals("[1,]", JsonText.check("[1,]"));
    }

    @Test
    void takesWhatDuckDbTakes() {
        for (String text : List.of("NaN", "nan", "NAN", "-nan", "Infinity", "-Infinity", "infinity", "inf", "INF",
                "Inf", "-inf", "[1,2,]", "{\"a\":1,}", "[\"a\",]", "\t1\n", "1\r\n", "null ", "\"\"", "1.5e+308",
                "-1e999", "1E-400", "{\"a\":[{\"b\":[[]]}]}", "\"\\u0000\"", "\"\u007f\u2028\"", "-0", "0.0e0")) {
            assertTrue(JsonText.valid(text), text);
        }
        for (String text : List.of("", "infx", "'a'", "[1] [2]", "[,]", "[1,,2]", "{,}", "{\"a\":}", "{a:1}",
                "1.", ".5", "01", "+1", "-", "1e", "True", "nul", "nullx", "/* c */ 1", "1 // c", "\f1",
                "\u00a01", "\"\\x\"", "\"\\ud800\"", "\"tab\there\"")) {
            assertFalse(JsonText.valid(text), text);
        }
    }

    @Test
    void errorsAsDuckDbWritesThem() {
        assertEquals("Malformed JSON at byte 0 of input: unexpected character.  Input: \"abc\"", error("abc"));
        assertEquals("Malformed JSON at byte 6 of input: unexpected end of data.  Input: \"{\"a\":1\"",
                error("{\"a\":1"));
        assertEquals("Malformed JSON at byte 1 of input: unexpected character.  Input: \"{a:1}\"", error("{a:1}"));
        assertEquals("Malformed JSON at byte 0 of input: input length is 0.  Input: \"\"", error(""));
        assertEquals("Malformed JSON at byte 0 of input: invalid literal.  Input: \"not json\"", error("not json"));
        assertEquals("Malformed JSON at byte 8 of input: unexpected content after document.  Input: \"{\"a\":1} x\"",
                error("{\"a\":1} x"));
        assertEquals("Malformed JSON at byte 4 of input: unexpected content after document.  Input: \"nullx\"",
                error("nullx"));
        assertEquals("Malformed JSON at byte 4 of input: unexpected end of data.  Input: \"fals\"", error("fals"));
        assertEquals("Malformed JSON at byte 4 of input: unexpected control character in string.  Input: "
                + "\"\"tab\there\"\"", error("\"tab\there\""));
        assertEquals("Malformed JSON at byte 0 of input: number with leading zero is not allowed.  Input: \"01\"",
                error("01"));
        assertEquals("Malformed JSON at byte 2 of input: unexpected end of data.  Input: \"1.\"", error("1."));
        assertEquals("Malformed JSON at byte 3 of input: unexpected character.  Input: \"[1,,2]\"", error("[1,,2]"));
        assertEquals("Malformed JSON at byte 5 of input: unexpected character.  Input: \"{\"a\" 1}\"",
                error("{\"a\" 1}"));
        assertEquals("Malformed JSON at byte 2 of input: invalid escaped character in string.  Input: \"\"\\x\"\"",
                error("\"\\x\""));
        assertEquals("Malformed JSON at byte 1 of input: invalid escaped sequence in string.  Input: \"\"\\u12\"\"",
                error("\"\\u12\""));
        assertEquals("Malformed JSON at byte 7 of input: no low surrogate in string.  Input: \"\"\\ud800\"\"",
                error("\"\\ud800\""));
        assertEquals("Malformed JSON at byte 1 of input: invalid high surrogate in string.  Input: \"\"\\udc00x\"\"",
                error("\"\\udc00x\""));
        // The byte, not the character: é takes two.
        assertEquals("Malformed JSON at byte 7 of input: unexpected content after document.  Input: \"[\"\u00e9\",]x\"",
                error("[\"\u00e9\",]x"));
        assertEquals("Malformed JSON at byte 0 of input: unexpected character.  Input: \"x{\"a\": 1, \"b\": "
                + "[1, 2, {\"c\": \"x\"}], \"s\": \"h\\u00e...\"",
                error("x{\"a\": 1, \"b\": [1, 2, {\"c\": \"x\"}], \"s\": \"h\\u00e9\", \"n\": null}"));
    }

    @Test
    void minifiesAsDuckDb() {
        assertEquals("{\"a\":\"h\u00e9\",\"b\":\"/\"}", JsonText.minify("{ \"a\" : \"h\\u00e9\" , \"b\" : \"\\/\" }"));
        assertEquals("[1,2]", JsonText.minify(" [1, 2,] "));
        assertEquals("{\"a\":1,\"a\":2}", JsonText.minify("{\"a\":1,\"a\":2}"));
        assertEquals("\"\uD83D\uDE00\"", JsonText.minify("\"\\ud83d\\ude00\""));
        assertEquals("\"\\u0001\\u001F\u007f\"", JsonText.minify("\"\\u0001\\u001f\\u007f\""));
        assertEquals("\"\\t\\n\\r\\b\\f\"", JsonText.minify("\"\\t\\n\\r\\b\\f\""));
        assertEquals("\"\\u0000\"", JsonText.minify("\"\\u0000\""));
        assertEquals("{}", JsonText.minify("{ }"));
        assertEquals("[[],{}]", JsonText.minify("[ [ ] , { } ]"));
    }

    @Test
    void numbersMinifyAsDuckDb() {
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("1.0", "1.0");
        expected.put("1e5", "100000.0");
        expected.put("1E+05", "100000.0");
        expected.put("-0", "0");
        expected.put("-0.0", "-0.0");
        expected.put("0.10", "0.1");
        expected.put("1E2", "100.0");
        expected.put("1.5e300", "1.5e300");
        expected.put("100e-2", "1.0");
        expected.put("1.5e+308", "1.5e308");
        expected.put("-1e999", "-1e999");
        expected.put("1E-400", "0.0");
        expected.put("123.456e10", "1234560000000.0");
        expected.put("-12E-3", "-0.012");
        expected.put("1e-320", "1e-320");
        expected.put("2.5e-310", "2.5e-310");
        expected.put("123456789012345678901234567890", "123456789012345678901234567890");
        expected.put("18446744073709551616", "18446744073709551616");
        expected.put("-9223372036854775809", "-9223372036854775809");
        expected.put("NaN", "NaN");
        expected.put("inf", "inf");
        expected.put("-Infinity", "-Infinity");
        expected.forEach((in, out) -> assertEquals(out, JsonText.minify(in), in));
    }

    @Test
    void doublesFormatAsDuckDb() {
        assertEquals("0.30000000000000004", JsonWriter.formatDouble(0.1 + 0.2));
        assertEquals("100000000000000000000.0", JsonWriter.formatDouble(1e20));
        assertEquals("1e21", JsonWriter.formatDouble(1e21));
        assertEquals("0.000001", JsonWriter.formatDouble(1e-6));
        assertEquals("1e-7", JsonWriter.formatDouble(1e-7));
        assertEquals("0.00001", JsonWriter.formatDouble(1e-5));
        assertEquals("-1.5e-10", JsonWriter.formatDouble(-1.5e-10));
        assertEquals("123456789.0", JsonWriter.formatDouble(123456789.0));
        assertEquals("10000000000000000.0", JsonWriter.formatDouble(1e16));
        assertEquals("5e-324", JsonWriter.formatDouble(Double.MIN_VALUE));
        assertEquals("2.2250738585072014e-308", JsonWriter.formatDouble(Double.MIN_NORMAL));
        assertEquals("1.7976931348623157e308", JsonWriter.formatDouble(Double.MAX_VALUE));
        assertEquals("3.3999999521443642e38", JsonWriter.formatDouble(3.4e38f));
        assertEquals("0.10000000149011612", JsonWriter.formatDouble(0.1f));
        assertEquals("-0.0", JsonWriter.formatDouble(-0.0));
        assertEquals("NaN", JsonWriter.formatDouble(Double.NaN));
        assertEquals("-Infinity", JsonWriter.formatDouble(Double.NEGATIVE_INFINITY));
    }

    @Test
    void writesValuesAsDuckDb() {
        assertEquals("\"a\\\"b\\\\c\\n\\u0001\u00e9\u007f\u2028\\u001F\"",
                JsonWriter.quote("a\"b\\c\n\u0001\u00e9\u007f\u2028\u001f"));
        assertEquals("1.25", write(new BigDecimal("1.25"), DataType.decimal(5, 2)));
        assertEquals("1.0", write(new BigDecimal("1.000"), DataType.decimal(15, 3)));
        assertEquals("10.0", write(new BigDecimal("10"), DataType.decimal(4, 0)));
        assertEquals("1.000", write(new BigDecimal("1.000"), DataType.decimal(16, 3)));
        assertEquals("10", write(new BigDecimal("10"), DataType.decimal(19, 0)));
        assertEquals("1.23456789012345678", write(new BigDecimal("1.23456789012345678"), DataType.decimal(18, 17)));
        assertEquals("\"2026-01-02\"", write(20455, DataType.DATE));
        assertEquals("\"\\\\x01AB\"", write(new byte[] {1, 'A', 'B'}, DataType.BLOB));
        assertEquals("[1,null,3]", write(Arrays.asList(1, null, 3), DataType.listOf(DataType.INTEGER)));
        assertEquals("{\"a\":1,\"b\":[true]}", write(List.of(1, List.of(true)), DataType.struct(
                new DataType.Struct.Field("a", DataType.INTEGER),
                new DataType.Struct.Field("b", DataType.listOf(DataType.BOOLEAN)))));
        Map<Object, Object> map = new LinkedHashMap<>();
        map.put(1, "x");
        assertEquals("{\"1\":\"x\"}", write(map, DataType.mapOf(DataType.INTEGER, DataType.VARCHAR)));
        assertEquals("[{\"a\" : 1}]", write(List.of("{\"a\" : 1}"), DataType.listOf(DataType.JSON)));
        assertEquals("[{\"a\":1}]", JsonWriter.write(List.of("{\"a\" : 1}"), DataType.listOf(DataType.JSON),
                ZoneOffset.UTC, true));
        assertEquals("NaN", write(Double.NaN, DataType.DOUBLE));
        assertEquals("170141183460469231731687303715884105727", write(
                new java.math.BigInteger("170141183460469231731687303715884105727"), DataType.HUGEINT));
    }

    private static String write(Object value, DataType type) {
        return JsonWriter.write(value, type, ZoneOffset.UTC, false);
    }

    @Test
    void parsesIntoATree() {
        Object tree = JsonText.parse("{\"a\": [1, 1.5, \"x\", true, null], \"a\": {}}");
        JsonText.Members m = (JsonText.Members) tree;
        assertEquals(List.of("a", "a"), m.keys());
        List<?> array = (List<?>) m.values().get(0);
        assertEquals(new JsonText.JsonNumber("1"), array.get(0));
        assertTrue(((JsonText.JsonNumber) array.get(0)).whole());
        assertFalse(((JsonText.JsonNumber) array.get(1)).whole());
        assertEquals("x", array.get(2));
        assertEquals(Boolean.TRUE, array.get(3));
        assertSame(JsonText.NULL, array.get(4));
        assertEquals(new JsonText.Members(List.of(), List.of()), m.values().get(1));
        assertTrue(Double.isNaN(((JsonText.JsonNumber) JsonText.parse("-nan")).toDouble()));
        assertEquals(Double.NEGATIVE_INFINITY, ((JsonText.JsonNumber) JsonText.parse("-Inf")).toDouble());
    }

    @Test
    void readsDeepNestingWithoutRecursion() {
        String deep = "[".repeat(100_000) + "]".repeat(100_000);
        assertEquals(deep, JsonText.minify(deep));
    }
}
