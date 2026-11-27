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

package net.fyrql;

import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The type JSON where FyrQL goes beyond DuckDB, and where the corpus cannot compare with it. */
class JsonTest {

    private static final String DOC = "'{\"a\": 1, \"b\": [1, 2, {\"c\": \"x\"}], \"0\": \"zero\", \"a b\": true}'"
            + "::JSON";

    private static List<Object> row(FyrQL engine, String sql) {
        return Arrays.asList(engine.rows(sql).get(0));
    }

    @Test
    void textArrayPathsOfPostgreSql() {
        try (FyrQL engine = FyrQL.builder().build()) {
            assertEquals(Arrays.asList("\"x\"", "1", "zero",
                    "{\"a\":1,\"b\":[1,2,{\"c\":\"x\"}],\"0\":\"zero\",\"a b\":true}", "true", null),
                    row(engine, "SELECT j #> '{b,2,c}', j #>> '{b,0}', j #>> '{0}', j #> '{}',"
                            + " j #>> '{ \"a b\" }', j #> '{b,9}' FROM (SELECT " + DOC + " AS j)"));
            assertEquals("JSON", engine.plan("SELECT " + DOC + " #> '{a}'").schema().type(0).sqlName());
            assertEquals("VARCHAR", engine.plan("SELECT " + DOC + " #>> '{a}'").schema().type(0).sqlName());
            assertTrue(assertThrows(RuntimeException.class, () -> engine.rows("SELECT " + DOC + " #> 'a'"))
                    .getMessage().contains("malformed array literal: \"a\""));
            assertTrue(assertThrows(RuntimeException.class, () -> engine.rows("SELECT j #> p FROM (SELECT " + DOC
                    + " AS j, '{a}' AS p)")).getMessage().contains("not a constant text"));
        }
    }

    @Test
    void anArrowBindsMoreTightlyThanAComparisonUnlikeInDuckDb() {
        try (FyrQL engine = FyrQL.builder().build()) {
            // DuckDB reads j -> 'a' = '1' as j -> ('a' = '1') and fails; FyrQL reads it as PostgreSQL does.
            assertEquals(List.of(true, "1x", true), row(engine, "SELECT j -> 'a' = '1', j -> 'a' || 'x',"
                    + " j -> 'b' -> 2 ->> 'c' = 'x' FROM (SELECT " + DOC + " AS j)"));
            // JSqlParser reads (x) -> y as a lambda.
            assertEquals(List.of("2"), row(engine, "SELECT (j -> 'b') -> 1 FROM (SELECT " + DOC + " AS j)"));
        }
    }

    @Test
    void pathsReadPerRow() {
        try (FyrQL engine = FyrQL.builder().build()) {
            List<Object[]> rows = engine.rows("SELECT j -> p, j ->> p FROM (VALUES ('$.a'), ('/b/0'), ('a b'), (NULL),"
                    + " ('$.zz')) q(p), (SELECT " + DOC + " AS j) ORDER BY p NULLS LAST");
            assertEquals(Arrays.asList("1", "1"), Arrays.asList(rows.get(0)));
            assertEquals(Arrays.asList(null, null), Arrays.asList(rows.get(1)));
            assertEquals(Arrays.asList("1", "1"), Arrays.asList(rows.get(2)));
            assertEquals(Arrays.asList("true", "true"), Arrays.asList(rows.get(3)));
            assertEquals(Arrays.asList(null, null), Arrays.asList(rows.get(4)));
            assertTrue(assertThrows(RuntimeException.class, () -> engine.rows("SELECT j -> p FROM (SELECT " + DOC
                    + " AS j, '$x' AS p)")).getMessage().contains("JSON path error near 'x'"));
            assertEquals(Arrays.asList(Arrays.asList("1", null)), row(engine, "SELECT j -> [p, NULL]"
                    + " FROM (SELECT " + DOC + " AS j, 'a' AS p)"));
        }
    }

    @Test
    void stringFunctionsTakeJsonAsText() {
        try (FyrQL engine = FyrQL.builder().build()) {
            assertEquals(List.of(6L, "[1, 2]x", "VARCHAR"), row(engine, "SELECT length(j), j || 'x', typeof(upper(j))"
                    + " FROM (SELECT '[1, 2]'::JSON AS j) q"));
            assertTrue(assertThrows(RuntimeException.class, () -> engine.rows("SELECT abs('1'::JSON)"))
                    .getMessage().contains("No function matches abs(JSON)"));
        }
    }

    @Test
    void jsonObjectNeedsKeys() {
        try (FyrQL engine = FyrQL.builder().build()) {
            assertTrue(assertThrows(RuntimeException.class, () -> engine.rows("SELECT json_object(k, 1) FROM"
                    + " (SELECT CAST(NULL AS VARCHAR) AS k)")).getMessage()
                    .contains("json_object() keys cannot be NULL"));
        }
        try (FyrQL engine = FyrQL.builder().timeZone(ZoneId.of("Europe/Berlin")).build()) {
            assertEquals(List.of("{\"t\":\"2026-01-02 03:04:05+01\"}", "\"2026-01-02 03:04:05+01\""),
                    row(engine, "SELECT json_object('t', TIMESTAMPTZ '2026-01-02 02:04:05+00'),"
                            + " to_json(TIMESTAMPTZ '2026-01-02 02:04:05+00')"));
        }
    }
}
