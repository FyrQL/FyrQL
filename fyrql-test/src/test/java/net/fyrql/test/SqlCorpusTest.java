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

package net.fyrql.test;

import net.fyrql.FyrQL;
import net.fyrql.connector.parquet.ParquetConnector;
import net.fyrql.core.function.FunctionRegistry;
import net.fyrql.core.plan.PlanNode;
import net.fyrql.core.plan.Plans;
import net.fyrql.core.plan.TableRef;
import net.fyrql.core.type.DataType;
import net.fyrql.core.type.Schema;
import net.fyrql.sql.SqlException;
import net.fyrql.sql.bind.Binder;
import net.fyrql.sql.parse.SqlParser;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Runs a corpus of SQL texts in FyrQL and in DuckDB, over the same tables:
 * FyrQL parses and binds each text, DuckDB runs the text as it is, and the
 * column types and rows must agree. Texts that must not bind fail in both
 * engines, FyrQL with the expected message; the known deviations fail in
 * FyrQL only.
 */
public class SqlCorpusTest {

    public static final List<String> QUERIES = List.of(
            // Columns, literals and operators
            "SELECT * FROM t",
            "SELECT a, b FROM t WHERE a > 2",
            "SELECT A, T.B, t.c FROM t",
            "SELECT main.t.a, memory.main.t.b FROM t",
            "SELECT * FROM memory.main.t WHERE a = 1",
            "SELECT * FROM main.t WHERE a = 1",
            "SELECT a + 1, a * 2 - e, c / 2, a // 2, a % 3, -a, +a FROM t",
            "SELECT e + 1, e * 2, e - 1000, typeof(e + 1), typeof(e + 1000) FROM t",
            "SELECT m + 1, m * 10, s + 1, h + 1, g + 1, fl + 1, m + 1.5, s // 2, typeof(m + 1) FROM w",
            "SELECT 1, 2147483648, -2147483648, 9223372036854775808, -9223372036854775808, 1.50, .5, 1e3, 'x',"
                    + " true, NULL, DATE '2024-02-29', TIMESTAMP '2024-01-01 10:00:00'",
            "SELECT typeof(1), typeof(-2147483648), typeof(1.50), typeof(1e3), typeof(NULL), typeof('a'),"
                    + " typeof(NULL + 1), typeof(-NULL)",
            "SELECT a FROM t WHERE b = 'x' OR c < 0 AND NOT e = 4",
            "SELECT a FROM t WHERE b IS NULL OR d IS NOT NULL AND a BETWEEN 2 AND 4",
            "SELECT a FROM t WHERE a NOT BETWEEN 2 AND 4",
            "SELECT a, a IN (1, 3, 5), a NOT IN (2), b IN ('x', 'Z'), a IN (1.5, 2), a IN (1, '2') FROM t",
            "SELECT a FROM t WHERE b LIKE 'x%' OR b ILIKE 'z' OR b NOT LIKE '_'",
            "SELECT a, a IS DISTINCT FROM e, b IS NOT DISTINCT FROM 'x', a IS NULL, b IS NOT NULL FROM t",
            "SELECT a FROM t WHERE 1",
            "SELECT a FROM t WHERE a",
            "SELECT a FROM t WHERE NULL",
            "SELECT CASE WHEN a > 3 THEN 'big' WHEN a = 1 THEN 'one' ELSE 'small' END,"
                    + " CASE b WHEN 'x' THEN 1 WHEN 'y' THEN 2 END, CASE a WHEN 1 THEN 'one' WHEN '2' THEN 'two' END"
                    + " FROM t",
            "SELECT CASE WHEN a > 3 THEN e ELSE 0 END, coalesce(e, 0), coalesce(b, 'none'), ifnull(c, 1),"
                    + " nullif(a, 2), nullif(e, 3), if(a > 2, 'y', 'n'), coalesce(a, '7'), coalesce(NULL, 1, 2.5) FROM t",
            "SELECT CASE WHEN s > 3 THEN m ELSE 0 END, coalesce(m, 0), greatest(s, 1), least(s, 1) FROM w",
            "SELECT CAST(a AS VARCHAR), a::DOUBLE, TRY_CAST(b AS INTEGER), CAST('2024-01-02' AS DATE),"
                    + " CAST(c AS DECIMAL(10,2)), CAST(NULL AS VARCHAR) FROM t",
            "SELECT a FROM t WHERE d = '2024-01-02'",
            "SELECT a FROM t WHERE d > '2024-01-01' AND a <> '3'",
            "SELECT a, b = 1 FROM t WHERE b IS NULL",
            "SELECT a || b, b || 1, d || '', upper(b) || lower(b), concat(a, b, NULL), 'a' || NULL FROM t",
            "SELECT length(b), substring(b, 1, 1), replace(b, 'x', 'q'), strpos(b, 'y'), trim('  a  ') FROM t",
            // Regular expressions, series, lists as text and strings with escapes, as PostgreSQL clients send them
            "SELECT b, regexp_matches(b, '[xy]'), regexp_full_match(b, 'x'), b ~ '[a-z]', b !~ 'x',"
                    + " regexp_matches(b, 'z', 'i'), regexp_matches(b, '.', 'l'), regexp_full_match(b, 'X', 'ci')"
                    + " FROM t",
            "SELECT regexp_replace(b, '([xy])', '<\\1\\0>'), regexp_replace('aaa', 'a*', 'X', 'g'),"
                    + " regexp_replace('abc', '', '-', 'g'), regexp_replace('a.b.c', '.', '!', 'gl'),"
                    + " regexp_replace('abcabc', 'b', 'X'), regexp_extract(b, '[a-z]'),"
                    + " regexp_extract('abc', '(a)(b)', 2), regexp_extract('abc', 'x'),"
                    + " regexp_extract('ABC', 'b', 0, 'i')"
                    + " FROM t",
            "SELECT generate_series(1, 3), range(1, 3), generate_series(3), range(0), generate_series(5, 1, -2),"
                    + " range(5, 1, -2), generate_series(1, 3, 0), range(1, 9, 3), generate_series(a, 3) FROM t",
            // Series of timestamps, also from dates, with an interval as the step, which adds to each value in turn.
            "SELECT range(DATE '2024-01-01', DATE '2024-01-04', INTERVAL 1 DAY) AS r,"
                    + " generate_series(TIMESTAMP '2024-01-01', TIMESTAMP '2024-01-02', INTERVAL '6 hours') AS g,"
                    + " range(TIMESTAMP '2024-01-31', TIMESTAMP '2024-06-01', INTERVAL 1 MONTH) AS m,"
                    + " generate_series(TIMESTAMP '2024-01-03', TIMESTAMP '2024-01-01', INTERVAL '-12 hours') AS b,"
                    + " range(TIMESTAMP '2024-01-01', CAST(NULL AS TIMESTAMP), INTERVAL 1 DAY) AS n,"
                    + " range(TIMESTAMP '2024-01-01', TIMESTAMP '2024-01-03', INTERVAL 0 DAY) AS z,"
                    + " range(TIMESTAMP '2024-01-01', TIMESTAMP '2024-01-03', INTERVAL '-1 day') AS w",
            // A series in FROM is a table of one column, named after the function.
            "SELECT * FROM range(5)",
            "SELECT * FROM range(1, 10, 3), generate_series(1, 3) t(i) ORDER BY ALL",
            "SELECT r.range, s.range FROM range(3) r, range(2) s ORDER BY ALL",
            "SELECT t.* FROM range(1, 3) t",
            "SELECT range.range FROM range(1, 3) WHERE range > 1",
            "SELECT a, i FROM t, LATERAL generate_series(1, t.e % 3) g(i) ORDER BY ALL",
            "SELECT a, range FROM t, range(t.a % 4) WHERE b IS NOT NULL ORDER BY ALL",
            "SELECT a, range FROM t JOIN range(3) ON a = range ORDER BY ALL",
            "SELECT (SELECT count(*) FROM range(0)) AS a, (SELECT count(*) FROM range(5, 1)) AS b,"
                    + " (SELECT count(*) FROM range(5, 1, -2)) AS c, (SELECT count(*) FROM range(NULL)) AS d,"
                    + " (SELECT count(*) FROM generate_series(2)) AS e",
            "SELECT sum(range), count(*) FROM range(1, 101)",
            "SELECT * FROM range(TIMESTAMP '2024-01-31', TIMESTAMP '2024-06-01', INTERVAL 1 MONTH)",
            "SELECT * FROM generate_series(DATE '2024-02-27', DATE '2024-03-02', INTERVAL 1 DAY) d(day)",
            "SELECT * FROM generate_series(TIMESTAMP '2024-01-03', TIMESTAMP '2024-01-01', INTERVAL '-12 hours')",
            "SELECT array_to_string([1, 2, NULL, 3], ','), array_to_string(['a', 'b'], '-'), array_to_string([], ','),"
                    + " array_to_string([1.5, 2.0], NULL), array_to_string([true, false], ''),"
                    + " array_to_string([DATE '2024-01-02'], ',')",
            "SELECT E'a\\nb', E'it''s', E'\\\\', E'\\x41\\101', length(e'\\t'), main.lower('A'), main.upper(b) FROM t",
            "SELECT [1, 2] || [3], [1] || [2.5], ['a'] || ['b', NULL], [] || [1], [1] || CAST(NULL AS INTEGER[]),"
                    + " list_concat([1], CAST(NULL AS INTEGER[])), list_concat([1], [2], [3]), array_cat([a], [e]),"
                    + " list_concat([a]), list_cat(CAST(NULL AS INTEGER[])) FROM t",
            "SELECT d + 1, d - 1, d - DATE '2024-01-01', year(d), month(d), day(d), date_part('year', d),"
                    + " date_part('epoch', d), extract(month FROM d), date_trunc('month', d),"
                    + " strftime(d, '%Y/%m/%d') FROM t",
            "SELECT CAST(DATE '1998-12-01' - INTERVAL '90' DAY AS DATE), CAST(DATE '2024-01-31' + INTERVAL 1 MONTH"
                    + " AS DATE), TIMESTAMP '2024-01-31 10:00:00' + INTERVAL '36' HOUR, d < DATE '2024-01-01'"
                    + " + INTERVAL '1' YEAR, a FROM t WHERE d >= DATE '2024-03-01' - INTERVAL '2' MONTHS",
            "SELECT ts, hour(ts), date_diff('day', ts, TIMESTAMP '2024-03-01 00:00:00'), strftime(ts, '%H:%M'),"
                    + " CAST(ts AS DATE), ts > DATE '2024-01-01' FROM w",
            "SELECT count(*) FROM t, w WHERE d < ts",
            "SELECT greatest(a, e, 2), least(c, 1), greatest(a, '7') FROM t",
            "SELECT round(c, 1), abs(c), floor(c), sign(c) FROM t",
            // Aggregation
            "SELECT count(*), count(b), count(DISTINCT b), sum(a), avg(c), min(b), max(d), sum(e), count() FROM t",
            "SELECT b, count(*), sum(a) FROM t GROUP BY b",
            "SELECT b, count(*) FROM t GROUP BY ALL",
            "SELECT b AS g, sum(a) AS s FROM t GROUP BY g HAVING s > 3",
            "SELECT a % 2, count(*) FROM t GROUP BY a % 2",
            "SELECT a % 2 AS k, count(*) FROM t GROUP BY 1",
            // DuckDB folds the minus signs into the position.
            "SELECT k % 2 AS x, count(*) FROM t GROUP BY -(-1) ORDER BY -(-1) DESC",
            "SELECT a % 2 AS a, count(*) FROM t GROUP BY a",
            "SELECT k, e, count(*) FROM t GROUP BY k, e",
            "SELECT k + 1, max(a) - min(a), count(*) + 1, sum(a) * 2 FROM t GROUP BY k",
            "SELECT count(*), sum(a), max(b) FROM t WHERE a > 10",
            "SELECT b, string_agg(CAST(a AS VARCHAR), '-' ORDER BY a DESC), string_agg(b) FROM t GROUP BY b",
            "SELECT list(a ORDER BY a), string_agg(b, NULL) FROM t",
            // DISTINCT ON keeps the first row of each value of its keys in the order, after QUALIFY.
            "SELECT DISTINCT ON (b) b, a, c FROM t ORDER BY b, a DESC",
            "SELECT DISTINCT ON (k) a, c FROM t ORDER BY k, c NULLS FIRST, a",
            "SELECT DISTINCT ON (a % 2) a, b FROM t ORDER BY a % 2, a",
            "SELECT DISTINCT ON (1) b, a FROM t ORDER BY 1, a",
            "SELECT DISTINCT ON (x) b AS x, a FROM t ORDER BY x, a DESC LIMIT 2",
            "SELECT DISTINCT ON (k) k, count(*) AS n FROM t GROUP BY k, b ORDER BY k, n DESC, b",
            "SELECT * FROM (SELECT DISTINCT ON (b) b, a FROM t ORDER BY b, a) s ORDER BY ALL",
            "SELECT DISTINCT ON (b) b, a, row_number() OVER (ORDER BY a) AS rn FROM t ORDER BY b, a",
            "SELECT DISTINCT ON (b) b, a FROM t QUALIFY row_number() OVER (ORDER BY a DESC) > 1 ORDER BY b, a",
            "SELECT DISTINCT ON (b) b FROM t ORDER BY b",
            // ANY and ALL, three-valued, with NULLs on both sides, empty, correlated, in WHERE and as values.
            "SELECT a, a = ANY (SELECT a FROM u) AS eq, a > ANY (SELECT a FROM u) AS gt, a <= ALL (SELECT a FROM u)"
                    + " AS le, a <> ALL (SELECT a FROM u) AS ne, a <> ANY (SELECT a FROM u) AS na,"
                    + " a = ALL (SELECT a FROM u) AS ea, a < SOME (SELECT n FROM u) AS lt FROM t ORDER BY a",
            "SELECT a, a > ANY (SELECT a FROM u WHERE false) AS g, a > ALL (SELECT a FROM u WHERE false) AS h,"
                    + " c >= ALL (SELECT a FROM u WHERE a > 100) AS i FROM t ORDER BY a",
            "SELECT a, c, c > ANY (SELECT a FROM u WHERE a IS NOT NULL) AS g,"
                    + " c < ALL (SELECT a FROM u WHERE a IS NOT NULL) AS l FROM t ORDER BY a",
            "SELECT a FROM t WHERE a > ANY (SELECT a FROM u) ORDER BY a",
            "SELECT a FROM t WHERE a < ALL (SELECT n FROM u WHERE n < 10) ORDER BY a",
            "SELECT a FROM t WHERE NOT (a >= ALL (SELECT a FROM u WHERE a IS NOT NULL)) ORDER BY a",
            "SELECT a, k, k > ANY (SELECT n FROM u WHERE u.a = t.a) AS g, k <= ALL (SELECT n FROM u WHERE u.a = t.a)"
                    + " AS l, k <> ANY (SELECT n FROM u WHERE u.a = t.a) AS d,"
                    + " a = ANY (SELECT n FROM u WHERE u.a = t.a) AS e FROM t ORDER BY a",
            "SELECT a FROM t WHERE k > ANY (SELECT n FROM u WHERE u.a = t.a) ORDER BY a",
            "SELECT a FROM t WHERE k <= ALL (SELECT n FROM u WHERE u.a = t.a) ORDER BY a",
            "SELECT k, max(a) > ANY (SELECT a FROM u) AS c FROM t GROUP BY k ORDER BY k",
            "SELECT a, 'q' >= ANY (SELECT f FROM u) AS s, d > ANY (SELECT DATE '2024-01-01') AS dd FROM t ORDER BY a",
            // A row with a subquery: NULL if no row matches and a value of either side is NULL, as in DuckDB.
            "SELECT a, b, (a, b) IN (SELECT a, f FROM u) AS i, (a, b) NOT IN (SELECT a, f FROM u) AS n FROM t"
                    + " ORDER BY a",
            "SELECT a, (a, k) IN (SELECT a, n FROM u WHERE a IS NOT NULL AND n IS NOT NULL) AS i FROM t ORDER BY a",
            "SELECT a FROM t WHERE (a, b) IN (SELECT a, 'x' FROM u) ORDER BY a",
            // A key of the order with a subquery, as Grafana orders its tables.
            "SELECT a FROM t ORDER BY (SELECT max(a) FROM u) - a, a",
            "SELECT a, b FROM t ORDER BY CASE WHEN a IN (SELECT a FROM u) THEN 0 ELSE 1 END, a, b",
            "SELECT a FROM t ORDER BY (SELECT count(*) FROM u WHERE u.a = t.a) DESC, a",
            "SELECT a FROM t WHERE (a, k) NOT IN (SELECT a, n FROM u WHERE a IS NOT NULL AND n IS NOT NULL)"
                    + " ORDER BY a",
            "SELECT a, (a, b) IN (SELECT a, f FROM u WHERE false) AS i FROM t ORDER BY a",
            // A row with a list compares as a struct, NULL equal to NULL.
            "SELECT a, b, (a, b) IN ((1, 'x'), (2, NULL)) AS i, (a, b) NOT IN ((2, NULL)) AS n FROM t ORDER BY a",
            "SELECT a FROM t WHERE (a, k) IN ((1, 10), (3, 20), (5, NULL)) ORDER BY a",
            // Grouping sets: the union of an aggregation per set, the groups a set leaves out NULL.
            "SELECT b, k, count(*) AS n, sum(a) AS s FROM t GROUP BY ROLLUP (b, k) ORDER BY ALL",
            "SELECT b, e, count(*) FROM t GROUP BY CUBE (b, e) ORDER BY ALL",
            "SELECT b, k, count(*) FROM t GROUP BY GROUPING SETS ((b, k), (b), ()) ORDER BY ALL",
            "SELECT b, count(*) FROM t GROUP BY GROUPING SETS ((b), (b)) ORDER BY ALL",
            "SELECT b, k, grouping(b), grouping(k), grouping(b, k), grouping_id(b, k), count(*) FROM t"
                    + " GROUP BY ROLLUP (b, k) ORDER BY ALL",
            "SELECT b, grouping(b) FROM t GROUP BY b ORDER BY ALL",
            "SELECT b, k, count(*) FROM t GROUP BY b, ROLLUP (k) ORDER BY ALL",
            "SELECT b, k, e, count(*) FROM t GROUP BY ROLLUP (b), CUBE (k, e) ORDER BY ALL",
            "SELECT count(*) FROM t GROUP BY ()",
            "SELECT count(*), sum(a) FROM t GROUP BY GROUPING SETS (())",
            "SELECT b, count(*) FROM t GROUP BY GROUPING SETS ((b), ()) HAVING count(*) > 1 ORDER BY ALL",
            "SELECT b, count(*) FROM t GROUP BY GROUPING SETS ((b), ()) HAVING grouping(b) = 1",
            "SELECT b, sum(a) FILTER (WHERE a > 1) AS f, count(DISTINCT k) AS d, avg(c) AS m FROM t"
                    + " GROUP BY ROLLUP (b) ORDER BY ALL",
            "SELECT b AS x, count(*) FROM t GROUP BY ROLLUP (x) ORDER BY ALL",
            "SELECT b, count(*) FROM t GROUP BY ROLLUP (1) ORDER BY ALL",
            "SELECT upper(b), count(*) FROM t GROUP BY ROLLUP (upper(b)) ORDER BY ALL",
            "SELECT b, k, count(*), rank() OVER (ORDER BY count(*) DESC, b, k) AS r FROM t GROUP BY ROLLUP (b, k)"
                    + " ORDER BY ALL",
            "SELECT t.b, u.f, count(*) AS n FROM t JOIN u ON t.a = u.a GROUP BY ROLLUP (t.b, u.f) ORDER BY ALL",
            "SELECT b, k, count(*) AS n FROM t GROUP BY CUBE (b, k) QUALIFY row_number() OVER"
                    + " (PARTITION BY grouping_id(b, k) ORDER BY count(*) DESC, b, k) = 1 ORDER BY ALL",
            "SELECT b, (SELECT count(*) FROM u) AS c, count(*) FROM t GROUP BY ROLLUP (b) ORDER BY ALL",
            "SELECT b, k, count(*) FROM t WHERE a > 1 GROUP BY ROLLUP (b, k) ORDER BY ALL",
            "SELECT * FROM (SELECT b, k, count(*) AS n FROM t GROUP BY ROLLUP (b, k)) s WHERE b IS NULL ORDER BY ALL",
            "SELECT b, k, count(*) FROM t GROUP BY GROUPING SETS ((b), (k)) ORDER BY ALL",
            "SELECT b, count(*) FROM t GROUP BY ROLLUP (b, b) ORDER BY ALL",
            "SELECT b, k, count(*) FROM t GROUP BY CUBE (b, k, b) ORDER BY ALL",
            "SELECT b, list(a ORDER BY a) AS l FROM t GROUP BY ROLLUP (b) ORDER BY ALL",
            "WITH c AS (SELECT b, sum(a) AS s FROM t GROUP BY b) SELECT b, sum(s) FROM c GROUP BY ROLLUP (b)"
                    + " ORDER BY ALL",
            "SELECT b, count(*) FROM t WHERE a > 100 GROUP BY ROLLUP (b)",
            "SELECT a FROM t WHERE k IN (SELECT count(*) * 10 FROM t GROUP BY ROLLUP (b)) ORDER BY a",
            "SELECT bool_and(NULL), bool_or(NULL) FROM t",
            "SELECT 'x' AS c, true AS d, count(*) FROM t GROUP BY GROUPING SETS (('x', true), ('x'), ()) ORDER BY ALL",
            // An aggregate with a filter takes the rows where it is true.
            "SELECT count(*) FILTER (WHERE a > 2), count(b) FILTER (WHERE a > 2), sum(a) FILTER (WHERE b = 'x'),"
                    + " avg(c) FILTER (WHERE c > 0), max(d) FILTER (WHERE e IS NOT NULL) FROM t",
            "SELECT b, count(*) FILTER (WHERE a % 2 = 0) AS even, sum(a) FILTER (WHERE a > 1), count(*), sum(a)"
                    + " FROM t GROUP BY b ORDER BY b",
            "SELECT k, count(DISTINCT b) FILTER (WHERE a > 1) AS cd, sum(DISTINCT a) FILTER (WHERE a < 5) AS sd"
                    + " FROM t GROUP BY k ORDER BY k",
            // Aggregates with DISTINCT of one column, grouped in two steps, beside counts, sums, min and max.
            "SELECT k, count(*), count(DISTINCT b), count(b), sum(a), min(b), max(d) FROM t GROUP BY k ORDER BY k",
            "SELECT count(DISTINCT a), sum(DISTINCT a), avg(DISTINCT a), count(*), sum(e) FROM t",
            "SELECT b, count(DISTINCT c), sum(DISTINCT c), avg(DISTINCT c), count(c) FROM t GROUP BY b ORDER BY b",
            "SELECT g, count(DISTINCT x), sum(DISTINCT x), count(*) FROM (VALUES (1, 0.0::DOUBLE), (1, -0.0::DOUBLE),"
                    + " (1, 'NaN'::DOUBLE), (1, 'NaN'::DOUBLE), (2, NULL), (2, 1.5), (3, NULL)) v(g, x)"
                    + " GROUP BY g ORDER BY g",
            "SELECT count(DISTINCT a), count(*), sum(a), count(a), sum(DISTINCT a) FROM t WHERE a > 1000",
            "SELECT k, count(DISTINCT b), count(*) FROM t WHERE a > 1000 GROUP BY k",
            "SELECT s, count(DISTINCT g), sum(DISTINCT m), avg(DISTINCT m), sum(m), sum(h), count(*) FROM w"
                    + " GROUP BY s ORDER BY s",
            "SELECT k, count(DISTINCT d), min(d), max(a) FROM t GROUP BY k ORDER BY k",
            "SELECT b, count(DISTINCT b), count(*) FROM t GROUP BY b ORDER BY b",
            "SELECT k, count(DISTINCT b) AS n FROM t GROUP BY k HAVING count(DISTINCT b) > 1 ORDER BY k",
            "SELECT t.k, count(DISTINCT u.f), count(*) FROM t JOIN u ON t.a = u.a GROUP BY t.k ORDER BY 1",
            // DISTINCT does not change min, max and the booleans; the others stay as they are.
            "SELECT k, min(DISTINCT c), max(DISTINCT b), bool_or(DISTINCT a > 2) FROM t GROUP BY k ORDER BY k",
            "SELECT k, count(DISTINCT a), count(DISTINCT b), avg(a), string_agg(DISTINCT b, ',' ORDER BY b)"
                    + " FROM t GROUP BY k ORDER BY k",
            "SELECT b, list(a ORDER BY a) FILTER (WHERE a > 1) AS l, string_agg(b, ',' ORDER BY a)"
                    + " FILTER (WHERE a IS NOT NULL) AS s FROM t GROUP BY b ORDER BY b",
            "SELECT count(*) FILTER (WHERE false) AS n, sum(a) FILTER (WHERE false) AS s, list(a) FILTER (WHERE false)"
                    + " AS l, count(*) FILTER (WHERE NULL) AS m, bool_or(a > 3) FILTER (WHERE b IS NULL) AS o FROM t",
            "SELECT b FROM t GROUP BY b HAVING count(*) FILTER (WHERE a > 1) > 0 ORDER BY b",
            "SELECT b, count(*) FILTER (WHERE a > 1) AS n FROM t GROUP BY ALL ORDER BY ALL",
            "SELECT sum(a) FILTER (WHERE e) AS s, count(*) FILTER (WHERE a) AS n FROM t",
            "SELECT b, sum(count(*) FILTER (WHERE a > 1)) OVER () AS s FROM t GROUP BY b ORDER BY b",
            "SELECT a, (SELECT count(*) FILTER (WHERE n > 1) FROM u WHERE u.a = t.a) AS c FROM t ORDER BY a",
            "SELECT string_agg(b, CAST(NULL AS VARCHAR)), string_agg(b, '-' || '+'), string_agg(b, upper('x')) FROM t",
            // A constant NULL argument folds a call to NULL, and its other arguments are not evaluated.
            "SELECT NULL::INT + CAST('b' AS INT), log(-1) - NULL::DOUBLE, upper(CAST('b' AS INT)::VARCHAR) || NULL::VARCHAR,"
                    + " NULL::DECIMAL(10,2) + 1, -NULL::DECIMAL(10,2), abs(NULL::DECIMAL(10,2)),"
                    + " round(NULL::DECIMAL(10,2), 1), NULL::DECIMAL(10,2) // 2, nullif(1, 1) + CAST('b' AS INT),"
                    + " NULL::TINYINT * 2, length(NULL::VARCHAR), NULL::VARCHAR || 'x', NULL::DATE + 1",
            "SELECT a + NULL::INT + CAST('b' AS INT), (e + 2147483647::INT * 2) * NULL::INT FROM t",
            "SELECT NULL::INT BETWEEN 1 AND CAST('b' AS INT), NULL::DECIMAL(6,2) NOT BETWEEN NULL::BIGINT AND -a FROM t",
            "SELECT NULL + m, m + NULL::DECIMAL(10,2), (NULL::DECIMAL(10,2) + m) + 1, typeof(NULL + m) FROM w",
            "SELECT NULL::DECIMAL(10,2) + m AS x FROM w UNION ALL SELECT DATE '2024-01-01'",
            // A boolean equals a fractional number as that number, and unites with any number.
            "SELECT 1.0::DOUBLE = true, 1.5::DOUBLE <> true, 1.00::DECIMAL(5,2) = true, 1.0::FLOAT IN (true),"
                    + " true IS DISTINCT FROM 1.0::DOUBLE, 2::HUGEINT > true, c = true, 1 IN (true, 2.5::DOUBLE) FROM t",
            "SELECT round(m, 1), round(m, -1), round(m, 0), round(m, 3), round(m), round(m, CAST(1 AS INTEGER)),"
                    + " round(999.99::DECIMAL(5,2), 1), round(-1.25::DECIMAL(5,2), 1), round(55::DECIMAL(2,0), -1),"
                    + " round(m, NULL::INT) FROM w",
            "SELECT 1.5 AS x UNION ALL SELECT true",
            // GROUP BY ALL with nothing to group by and no aggregate does not group.
            "SELECT 1.0100000000 FROM t GROUP BY ALL",
            "SELECT 1 + 1 AS x FROM t WHERE a > 1 GROUP BY ALL ORDER BY 1",
            "SELECT DISTINCT 1 FROM t GROUP BY ALL",
            // VALUES types its columns row by row: a later string literal takes the type of the column.
            "SELECT * FROM (VALUES (DATE '2024-01-01'), ('2024-01-02')) v(a)",
            "SELECT * FROM (VALUES (1), ('2')) v(a)",
            "SELECT * FROM (VALUES (1.5), ('2')) v(a)",
            "SELECT * FROM (VALUES (true), ('false')) v(a)",
            "SELECT * FROM (VALUES (1), (NULL), ('3')) v(a)",
            "SELECT right(b, 9223372036854775807), right(b, -4294967296), left(b, -4294967296) FROM t",
            "SELECT string_agg(b ORDER BY 1), list(a ORDER BY true), list(a ORDER BY -1) FROM t",
            "SELECT list('x' ORDER BY 'x'), list(-1.5 ORDER BY -1.5) FROM t",
            // Decimal arithmetic stays within 18 digits for operands of at most 18, while the scale allows.
            "SELECT 27 + 10.0300000000, a + 10.0300000000, 1.00000000000000000 + 1, 1.000000000000000000 + 1,"
                    + " 6.1400000000 * 11.0200000000, 1.123456789 * 1.123456789 FROM t",
            "SELECT substring('abc', -5, 3), substring('abc', 0, 1), substring('abc', 0, 2), substring('abc', 5, -3),"
                    + " substring('abcdef', -2147483648, 5), substring('x y', 17, -20), substring('abc', -4, -1),"
                    + " substring('abc', -5)",
            "SELECT * FROM (VALUES (CAST(0 AS TINYINT)), (-3)) v(a)",
            "SELECT * FROM (VALUES (-3), (CAST(0 AS TINYINT))) v(a)",
            // -2147483648 is a BIGINT literal that an INTEGER column before it takes.
            "SELECT * FROM (VALUES (22), (-2147483648), (CAST(0.440 AS DECIMAL(10,3)))) v(a)",
            "SELECT * FROM (VALUES (22), ((-2147483648)), (CAST(0.440 AS DECIMAL(10,3)))) v(a)",
            "VALUES (0, 22), (CAST((-7) AS TINYINT), (-2147483648)), (CAST((-1) AS TINYINT),"
                    + " CAST(0.440 AS DECIMAL(10,3)))",
            "SELECT * FROM (VALUES (22), (-2147483648), (1.5)) v(a)",
            "SELECT * FROM (VALUES (CAST(1 AS SMALLINT)), (-2147483648), (1.5)) v(a)",
            "SELECT * FROM (VALUES (CAST(1 AS TINYINT)), (100), (1.5)) v(a)",
            // The merged column of USING comes before other columns of its name.
            "SELECT a FROM t JOIN u USING (a) JOIN t AS t3 ON true",
            // A bare NULL of a subquery keeps its open type.
            "SELECT typeof(z), z >= '2024-07-29', z + 1 FROM (SELECT NULL AS z) s",
            "WITH c AS (SELECT NULL AS z) SELECT typeof(z) FROM c",
            "SELECT typeof(z) FROM (SELECT NULL AS z UNION ALL SELECT NULL) s",
            "SELECT typeof(z) FROM (SELECT CAST(NULL AS INTEGER) AS z) s",
            "SELECT typeof(z) FROM (SELECT NULL::DECIMAL(10,2) + 1 AS z) s",
            // A string literal converts only when a row reaches it.
            "SELECT a FROM (SELECT * FROM t WHERE false) s WHERE a = 'x' OR d = DATE 'abc' OR a IN (1, 'x')",
            "SELECT CASE WHEN a > 0 THEN 1 ELSE 'x' END, coalesce(a, 'x') FROM (SELECT * FROM t WHERE false) s",
            "SELECT * REPLACE (5 AS b) FROM (SELECT 1 AS B) s CROSS JOIN (SELECT 2 AS b, 3 AS c) p",
            // COALESCE and BETWEEN unite from left to right; CASE lets literals take the type of the others.
            "SELECT typeof(coalesce(1, 2, e)), typeof(coalesce(e, 1, 2)), typeof(CASE WHEN a > 0 THEN 1 WHEN a > 1"
                    + " THEN 2 ELSE e END), typeof(coalesce(d, '2024-01-01', '2024-01-02')) FROM t",
            "SELECT typeof(CASE WHEN a > 0 THEN 0 WHEN a > 1 THEN 18.64 ELSE e END), typeof(coalesce(e, 0, 1.5)),"
                    + " typeof(coalesce(0, e, 1.5)), typeof(coalesce(0, e, 70000, 1.5)), coalesce(0, e, 1.5) FROM t",
            "SELECT concat('', x), count(*) FROM (VALUES (CAST('-0.0' AS DOUBLE)), (0.0::DOUBLE)) v(x) GROUP BY x",
            "SELECT CAST(b AS INTEGER) FROM t INTERSECT SELECT a FROM t WHERE false",
            "SELECT typeof(CASE WHEN a > 0 THEN CAST(1 AS DECIMAL(30,0)) ELSE CAST(1 AS DECIMAL(20,15)) END),"
                    + " CASE WHEN a > 9 THEN CAST(10 AS DECIMAL(30,0)) ELSE CAST(1.123456789 AS DECIMAL(20,15)) END,"
                    + " typeof(coalesce(CAST(1 AS DECIMAL(38,2)), CAST(1 AS DECIMAL(38,5)))) FROM t",
            "SELECT '2024-01-02' BETWEEN d AND '2024-01-03', d BETWEEN '2024-01-01' AND '2024-01-03' FROM t",
            "SELECT typeof(CASE WHEN a > 0 THEN NULL END), typeof(CASE WHEN a > 0 THEN NULL END % 17.67),"
                    + " typeof(coalesce(NULL, NULL) + 1.5) FROM t",
            "SELECT typeof(x), typeof(x % 2) FROM (VALUES (NULL), (NULL)) v(x)",
            "SELECT typeof(round(NULL, 0)), typeof(abs(NULL)), typeof(sign(NULL)), typeof(trunc(NULL)),"
                    + " typeof(power(NULL, 2)), typeof(left(NULL, 2)), typeof(sqrt(NULL)), typeof(round(NULL, a)) FROM t",
            "SELECT CAST(4.75::FLOAT AS DECIMAL(18,4)), CAST(4.75::FLOAT AS DECIMAL(18,10)), CAST(3.75::FLOAT AS"
                    + " DECIMAL(38,10)), CAST(0.1::FLOAT AS DECIMAL(38,10)), CAST(0.1::DOUBLE AS DECIMAL(38,30)),"
                    + " CAST(1.1::FLOAT AS DECIMAL(18,9))",
            "SELECT 1.2600000000 % a, m * 2147483647, 1.2600000000 % 2147483647 FROM t, w",
            "SELECT typeof(CASE WHEN a > 0 THEN 10 WHEN a > 1 THEN s END), typeof(CASE WHEN true THEN 'a' ELSE 1 END),"
                    + " typeof(CASE WHEN true THEN 1 ELSE 'a' END), greatest(true, 2, 1.5), least(NULL::BOOLEAN, 3, 2.5)"
                    + " FROM t, w",
            "SELECT h FROM w WHERE h BETWEEN fl AND 8.100",
            "SELECT typeof(CASE WHEN a > 0 THEN -(-26) ELSE s END), typeof(greatest(17, NULL, s)),"
                    + " typeof(greatest(false, 1, CAST(9 AS TINYINT))) FROM t, w",
            "SELECT CAST(NULL AS INTEGER) AS x FROM t EXCEPT SELECT s FROM w",
            "SELECT if(NULL, 'Ab', total) FROM (SELECT NULL AS total, min(a) AS a2 FROM t) s0",
            // A call folded to a VARCHAR NULL takes the type of the others, like a string literal.
            "SELECT if(NULL, trim(NULL), total), typeof(if(a > 0, upper(NULL), 1)), typeof([upper(NULL), a]),"
                    + " typeof(coalesce(lower(NULL), 1)), CASE WHEN a > 0 THEN upper(NULL) ELSE DATE '2024-01-01' END,"
                    + " typeof(upper(NULL)), upper(NULL) < 1, a IN (upper(NULL), 2) FROM (SELECT false AS total) s0, t",
            "SELECT typeof(x) FROM (SELECT upper(NULL) AS x UNION ALL SELECT 1) s",
            "SELECT CAST(-5.125::DOUBLE AS DECIMAL(6,2)), CAST(2.625::DOUBLE AS DECIMAL(6,2)), CAST(-2.5::FLOAT AS"
                    + " DECIMAL(4,0))",
            "SELECT a FROM t ORDER BY true, DATE '2024-01-01', a",
            "SELECT true AS x UNION ALL SELECT 2.5::FLOAT",
            "SELECT bool_and(a > 0), bool_or(b = 'Z'), first(a ORDER BY a DESC), sum(1), avg(1), count(1) FROM t",
            // Standard deviations and variances
            "SELECT stddev(a), stddev_samp(c), stddev_pop(e), variance(k), var_samp(a), var_pop(c), stddev(NULL),"
                    + " typeof(var_pop(e)) FROM t",
            "SELECT k, stddev(a), var_pop(DISTINCT e ORDER BY e), variance(c) FILTER (WHERE a > 1), stddev_pop(a),"
                    + " var_samp(DISTINCT e) FROM t GROUP BY k ORDER BY k",
            "SELECT stddev(m), var_pop(s), variance(h), stddev_samp(g), var_samp(fl), stddev_pop(1.5) FROM w",
            "SELECT stddev(a), var_pop(a), variance(c), stddev_pop(c) FROM t WHERE a = 1",
            "SELECT stddev(x), var_pop(x) FROM (VALUES (0.1), (0.2), (0.3)) v(x)",
            "SELECT a, stddev(a) OVER (ORDER BY a ROWS 1 PRECEDING), var_pop(c) OVER (PARTITION BY k),"
                    + " variance(e) OVER (ORDER BY a ROWS BETWEEN 2 PRECEDING AND CURRENT ROW) FROM t ORDER BY a",
            // Covariances, correlations, regressions; DuckDB counts the pairs in a UINTEGER
            "SELECT corr(c, a), covar_pop(c, a), covar_samp(c, e), regr_slope(c, a), regr_intercept(c, a),"
                    + " regr_r2(c, a), regr_avgx(c, a), regr_avgy(c, a), regr_sxx(c, a), regr_syy(c, a),"
                    + " regr_sxy(c, a), regr_count(c, a)::BIGINT FROM t",
            "SELECT k, corr(c, a), covar_samp(a, e), regr_slope(e, a), regr_intercept(c, e), regr_r2(a, c),"
                    + " regr_count(c, a)::BIGINT FROM t GROUP BY k ORDER BY k",
            "SELECT corr(m, s), covar_pop(h, g), covar_samp(fl, m), regr_slope(g, s), regr_sxy(fl, h) FROM w",
            "SELECT corr(c, a) FILTER (WHERE a > 1), round(covar_pop(DISTINCT c, e), 12), regr_avgx(c, a ORDER BY a)"
                    + " FROM t",
            "SELECT corr(NULL, a), covar_pop(c, NULL), regr_count(NULL, NULL)::BIGINT FROM t",
            "SELECT corr(c, a), regr_slope(c, a), covar_samp(c, a), regr_intercept(c, a), regr_sxx(c, a) FROM t"
                    + " WHERE a = 1",
            "SELECT corr(x, y), regr_r2(x, y), regr_r2(y, x), regr_slope(y, x), regr_intercept(y, x)"
                    + " FROM (VALUES (1.0, 2.0), (2.0, 2.0), (3.0, 2.0)) v(x, y)",
            // DuckDB takes distinct pairs in the order of its hash table, which may change the last bit.
            "SELECT round(covar_pop(DISTINCT x, y), 12), covar_pop(x, y), regr_count(DISTINCT x, y)::BIGINT"
                    + " FROM (VALUES (1.0, 2.0), (1.0, 2.0), (2.0, 5.0), (1.0, 3.0)) v(x, y)",
            "SELECT corr(range::DOUBLE, (range * range)::DOUBLE), covar_samp(range, range * 2) FROM range(1000)",
            "SELECT a, corr(c, a) OVER (ORDER BY a ROWS 2 PRECEDING), covar_samp(c, e) OVER (PARTITION BY k),"
                    + " regr_slope(c, a) OVER (ORDER BY a) FROM t ORDER BY a",
            // arg_min and arg_max: of equal keys the first row, NULLs in either column skipped
            "SELECT arg_min(b, a), arg_max(b, a), argmin(a, c), argmax(d, c), min_by(c, d), max_by(e, b) FROM t",
            "SELECT arg_max(a, e), arg_min(a, k), arg_min(a, b), arg_max(c, d), arg_min(k, c) FROM t",
            "SELECT k, arg_min(b, c), arg_max(a, e), arg_max(DISTINCT b, e) FROM t GROUP BY k ORDER BY k",
            "SELECT arg_min(m, ts), arg_max(ts, h), arg_min(fl, s), arg_max(s, fl) FROM w",
            "SELECT arg_min(x, y), arg_max(x, y) FROM (VALUES ('a', [2]), ('b', [1]), ('c', [2])) v(x, y)",
            "SELECT arg_max(x, y), arg_min(x, y) FROM (VALUES ('a', -0.0), ('b', 0.0)) v(x, y)",
            "SELECT arg_max(x, y), arg_min(x, y) FROM (VALUES ('a', -0.0), ('b', 'NaN'::DOUBLE), ('c', 1.0)) v(x, y)",
            "SELECT a, arg_max(b, c) OVER (ORDER BY a), arg_min(a, e) OVER (PARTITION BY k) FROM t ORDER BY a",
            // Quantiles, median and mode
            "SELECT median(a), median(c), median(d), median(e), median(b), quantile_cont(c, 0.25),"
                    + " quantile_disc(c, 0.25), quantile(b, 0.9) FROM t",
            "SELECT median(m), median(s), median(h), median(g), median(fl), median(ts), quantile_cont(m, 0.333),"
                    + " quantile_cont(ts, 0.1) FROM w",
            "SELECT k, median(c), quantile_cont(a, [0.25, 0.5, 0.75]), quantile_disc(d, [0.1, 0.9]), mode(b)"
                    + " FROM t GROUP BY k ORDER BY k",
            "SELECT quantile_cont(a, -0.25), quantile_disc(a, -0.25), quantile_cont(c, 0), quantile_cont(c, 1),"
                    + " quantile_disc(c, 1), quantile_disc(a, [-0.75, -0.25]) FROM t",
            "SELECT quantile_disc(a, 0.3::DOUBLE), quantile_disc(a, 0.3), quantile_disc(a, 1 / 3),"
                    + " quantile_cont(a, 0.5 + 0.25), quantile_cont(c, CAST(0.5 AS FLOAT)) FROM t",
            "SELECT median(DISTINCT e), quantile_cont(DISTINCT e, 0.5), median(c) FILTER (WHERE a > 2),"
                    + " median(a ORDER BY a DESC) FROM t",
            "SELECT percentile_cont(0.25) WITHIN GROUP (ORDER BY c), percentile_disc(0.25) WITHIN GROUP"
                    + " (ORDER BY c DESC), percentile_cont(0.5) WITHIN GROUP (ORDER BY d),"
                    + " percentile_disc([0.25, 0.75]) WITHIN GROUP (ORDER BY a DESC),"
                    + " percentile_disc(0) WITHIN GROUP (ORDER BY a DESC) FROM t",
            "SELECT mode(b), mode(e), mode(k), mode() WITHIN GROUP (ORDER BY b), mode() WITHIN GROUP (ORDER BY b DESC),"
                    + " mode(e ORDER BY e DESC) FROM t",
            "SELECT a, median(c) OVER (PARTITION BY k), quantile_disc(b, 0.5) OVER (ORDER BY a ROWS 1 PRECEDING),"
                    + " mode(e) OVER (ORDER BY a) FROM t ORDER BY a",
            "SELECT median(x), quantile_cont(x, 0.5), quantile_disc(x, 0.5), mode(x)"
                    + " FROM (VALUES (1.0), ('NaN'::DOUBLE), (2.0), (2.0)) v(x)",
            "SELECT median(x), quantile_cont(x, [0.3, 0.7]), quantile_disc(x, [0.3, 0.7])"
                    + " FROM (VALUES (10), (20), (30), (40)) v(x)",
            "SELECT median(x) FROM (VALUES (TIMESTAMP '1960-01-01 00:00:00'), (TIMESTAMP '1960-01-01 00:00:00.000003'))"
                    + " v(x)",
            "SELECT median(x), median(y), quantile_cont(y, 0.3) FROM (VALUES (DATE '2026-01-01', TIME '10:00:00'),"
                    + " (DATE '2026-01-04', TIME '11:00:00')) v(x, y)",
            "SELECT median(x), quantile_cont(x, 0.5) FROM (VALUES (1::DECIMAL(38,0)), (2::DECIMAL(38,0))) v(x)",
            "SELECT median(NULL), quantile_disc(NULL, 0.5), quantile_cont(c, []) FROM t",
            "SELECT median(l), quantile_disc(s, 0.5), mode(l) FROM n",
            // WITH RECURSIVE
            "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 5) SELECT * FROM r",
            "WITH RECURSIVE r AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM r WHERE n < 3) SELECT * FROM r",
            "WITH RECURSIVE r AS (SELECT 1 UNION ALL SELECT \"1\" + 1 FROM r WHERE \"1\" < 3) SELECT * FROM r",
            "WITH RECURSIVE r(n) AS (SELECT 1::INTEGER UNION ALL SELECT n + 1::BIGINT FROM r WHERE n < 3)"
                    + " SELECT n, typeof(n) FROM r",
            "WITH RECURSIVE r(n) AS (SELECT 1::BIGINT UNION ALL SELECT (n + 1)::INTEGER FROM r WHERE n < 3)"
                    + " SELECT n, typeof(n) FROM r",
            "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT n + 0.5 FROM r WHERE n < 3) SELECT n, typeof(n) FROM r",
            "WITH RECURSIVE r(s) AS (SELECT 'a' UNION ALL SELECT s || 'a' FROM r WHERE length(s) < 3)"
                    + " SELECT s, typeof(s) FROM r",
            "WITH RECURSIVE r(n) AS (SELECT NULL UNION ALL SELECT 1 FROM r WHERE n IS NULL) SELECT n, typeof(n) FROM r",
            "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r) SELECT * FROM r LIMIT 5",
            "WITH RECURSIVE r(a, b) AS (SELECT 0, 1 UNION ALL SELECT b, a + b FROM r WHERE b < 50) SELECT a FROM r",
            "WITH RECURSIVE emp(id, boss, name) AS (VALUES (1, NULL, 'root'), (2, 1, 'a'), (3, 1, 'b'),"
                    + " (4, 2, 'c'), (5, 4, 'd')), r(id, name, depth) AS (SELECT id, name, 0 FROM emp"
                    + " WHERE boss IS NULL UNION ALL SELECT e.id, e.name, r.depth + 1 FROM emp e"
                    + " JOIN r ON e.boss = r.id) SELECT * FROM r ORDER BY id",
            "WITH RECURSIVE emp(id, boss, name) AS (VALUES (1, NULL, 'root'), (2, 1, 'a'), (3, 1, 'b'),"
                    + " (4, 2, 'c'), (5, 4, 'd')), r(id, path) AS (SELECT id, [id] FROM emp WHERE boss IS NULL"
                    + " UNION ALL"
                    + " SELECT e.id, list_concat(r.path, [e.id]) FROM emp e, r WHERE e.boss = r.id) SELECT * FROM r"
                    + " ORDER BY id",
            "WITH RECURSIVE edge(src, dst) AS (VALUES (1, 2), (2, 3), (3, 1), (3, 4)), r(n) AS (SELECT 1 UNION"
                    + " SELECT dst FROM edge JOIN r ON src = n) SELECT * FROM r ORDER BY n",
            "WITH RECURSIVE edge(src, dst) AS (VALUES (1, 2), (2, 3), (3, 1), (3, 4)), r(n) AS (SELECT 1 UNION ALL"
                    + " SELECT dst FROM edge JOIN r ON src = n) SELECT * FROM r LIMIT 7",
            "WITH RECURSIVE r(n) AS (VALUES (1), (1) UNION SELECT n FROM r) SELECT * FROM r",
            "WITH RECURSIVE r(n) AS (VALUES (1), (1) UNION ALL SELECT n + 1 FROM r WHERE n < 2) SELECT * FROM r",
            "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT a.n + b.n FROM r a, r b WHERE a.n < 4) SELECT * FROM r",
            "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL (SELECT n + 1 FROM r WHERE n < 3 ORDER BY n LIMIT 1))"
                    + " SELECT * FROM r",
            "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < (SELECT max(n) FROM r))"
                    + " SELECT * FROM r",
            "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT x FROM (SELECT n + 1 AS x FROM r) q WHERE x < 4)"
                    + " SELECT * FROM r",
            "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r LEFT JOIN t ON t.a = r.n WHERE n < 3)"
                    + " SELECT * FROM r",
            "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 3 AND n NOT IN"
                    + " (SELECT n FROM r)) SELECT * FROM r",
            "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT row_number() OVER () + n FROM r WHERE n < 3)"
                    + " SELECT * FROM r",
            "WITH RECURSIVE r(n) AS (SELECT 1) SELECT * FROM r",
            "WITH RECURSIVE a(n) AS (SELECT 1), r(n) AS (SELECT n FROM a UNION ALL SELECT n + 1 FROM r WHERE n < 3)"
                    + " SELECT * FROM r",
            "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 3) SELECT * FROM r x"
                    + " JOIN r y USING (n)",
            "WITH RECURSIVE r(n, m) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 3) SELECT * FROM r",
            "WITH RECURSIVE r(n) AS (SELECT 1, 2 UNION ALL SELECT n + 1, 2 FROM r WHERE n < 3) SELECT * FROM r",
            "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 3)"
                    + " SELECT (SELECT sum(n) FROM r), (SELECT count(*) FROM r)",
            "SELECT * FROM (WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 3)"
                    + " SELECT * FROM r) q",
            "WITH RECURSIVE r(n) AS MATERIALIZED (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 3) SELECT * FROM r",
            "WITH RECURSIVE r(n) AS NOT MATERIALIZED (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 3)"
                    + " SELECT * FROM r x, r y",
            "WITH RECURSIVE r(n) AS (SELECT a FROM t WHERE a < 3 UNION SELECT n + 2 FROM r WHERE n < 6)"
                    + " SELECT n, count(*) FROM r GROUP BY n ORDER BY n",
            "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 10000)"
                    + " SELECT count(*), sum(n) FROM r",
            // LATERAL, explicit and implicit
            "SELECT u.a, q.v FROM u, LATERAL (SELECT u.a * 10 AS v) q ORDER BY u.a, q.v",
            "SELECT u.a, v FROM u, (SELECT u.a * 10 AS v) ORDER BY 1, 2",
            "SELECT f, v FROM u, (SELECT n + 1 AS v) ORDER BY 1, 2",
            "SELECT * FROM u, LATERAL (SELECT n * 2 AS twice) ORDER BY ALL",
            "SELECT u.f, q.b FROM u, LATERAL (SELECT b FROM t WHERE t.a = u.a) q ORDER BY 1, 2",
            "SELECT u.f, q.a, q.c FROM u, LATERAL (SELECT a, c FROM t WHERE t.k >= u.n ORDER BY c DESC NULLS LAST"
                    + " LIMIT 2) q ORDER BY 1, 2, 3",
            "SELECT u.f, q.cnt, q.m FROM u, LATERAL (SELECT count(*) AS cnt, max(c) AS m FROM t WHERE t.a = u.a) q"
                    + " ORDER BY 1, 2",
            "SELECT u.f, q.b FROM u LEFT JOIN LATERAL (SELECT b FROM t WHERE t.a = u.a AND b IS NOT NULL ORDER BY b"
                    + " LIMIT 1) q ON true ORDER BY 1, 2",
            "SELECT u.f, q.b, q.e FROM u LEFT JOIN LATERAL (SELECT b, e FROM t WHERE t.a <= u.a) q ON q.e > 3"
                    + " ORDER BY 1, 2, 3",
            "SELECT u.f, q.b, q.e FROM u JOIN LATERAL (SELECT b, e FROM t WHERE t.a <= u.a) q ON q.e > 3"
                    + " ORDER BY 1, 2, 3",
            "SELECT u.f, q.b FROM u CROSS JOIN LATERAL (SELECT b FROM t WHERE t.a = u.a LIMIT 1) q ORDER BY 1, 2",
            "SELECT u.a, q.v FROM u, LATERAL (SELECT sum(t.a) OVER () + u.n AS v FROM t WHERE t.k = 10 LIMIT 1) q"
                    + " ORDER BY 1",
            "SELECT x.a, y.v, z.w FROM u x, LATERAL (SELECT x.a + 1 AS v) y, LATERAL (SELECT y.v * 2 AS w) z"
                    + " ORDER BY 1",
            "SELECT x.a, y.v FROM u x, LATERAL (SELECT (SELECT x.a + 1) AS v) y ORDER BY 1",
            "SELECT x.a, y.v FROM u x, LATERAL (SELECT * FROM (SELECT x.a + 1 AS v) z) y ORDER BY 1",
            "SELECT x.a, y.v FROM u x, LATERAL (SELECT c AS v FROM t WHERE t.a = x.a UNION ALL SELECT x.n) y"
                    + " ORDER BY 1, 2",
            "SELECT x.f, y.b FROM u x, LATERAL (SELECT DISTINCT b FROM t WHERE t.a >= x.a) y ORDER BY 1, 2",
            "SELECT x.a, y.r FROM u x, LATERAL (SELECT * FROM range(x.a) r(r)) y ORDER BY 1, 2",
            "SELECT x.a, y.n FROM u x, LATERAL range(x.a) y(n) ORDER BY 1, 2",
            "SELECT x.a, w.a, w.z FROM u x, LATERAL (SELECT y.a, q.z FROM t y, LATERAL (SELECT x.a + y.a AS z) q) w"
                    + " ORDER BY 1, 2, 3",
            "SELECT x.f, y.s FROM u x, LATERAL (SELECT t.b AS s FROM t WHERE t.a = x.a AND t.c = (SELECT max(c)"
                    + " FROM t t2 WHERE t2.a = x.a)) y ORDER BY 1",
            "SELECT x.a, count(*) FROM u x, LATERAL (SELECT * FROM t WHERE t.a >= x.a) y GROUP BY x.a ORDER BY 1",
            "SELECT * FROM LATERAL (SELECT 1 AS x) q",
            "SELECT a.g, v.x FROM (VALUES (1, [1, 2]), (2, []), (3, NULL)) a(g, l) LEFT JOIN unnest(a.l) v(x) ON true"
                    + " ORDER BY 1, 2",
            "SELECT a.g, v.x FROM (VALUES (1, [1, 2]), (2, []), (3, NULL)) a(g, l) LEFT JOIN LATERAL unnest(a.l) v(x)"
                    + " ON true ORDER BY 1, 2",
            "SELECT a.g, v.x FROM (VALUES (1, [1, 2]), (2, [])) a(g, l) LEFT JOIN unnest(a.l) v(x) ON v.x > 1"
                    + " ORDER BY 1, 2",
            "SELECT a.g, r.n FROM (VALUES (1), (0)) a(g) LEFT JOIN range(a.g) r(n) ON true ORDER BY 1, 2",
            "SELECT * FROM n LEFT JOIN unnest(n.l) AS u(x) ON true",
            "SELECT * FROM t LEFT JOIN range(t.a) ON true",
            "SELECT regexp_replace('x y', 'x', 'z', NULL)",
            // A column of the subquery with a field of the name comes first, else a table of the outer query.
            "SELECT x FROM (SELECT 7 AS c1, 1 AS x) AS c0 WHERE EXISTS (SELECT 1 FROM (SELECT {'c1': 5} AS c0) AS b1"
                    + " WHERE c0.c1 = 7)",
            "SELECT x FROM (SELECT 7 AS c1, 1 AS x) AS c0 WHERE EXISTS (SELECT 1 FROM (SELECT {'c1': 5} AS c0) AS b1"
                    + " WHERE b1.c0.c1 = 5)",
            "SELECT x FROM (SELECT 7 AS c1, 1 AS x) AS c0 WHERE EXISTS (SELECT 1 FROM (SELECT 5 AS c0) AS b1"
                    + " WHERE c0.c1 = 7)",
            // JSON: casts keep the text, values are written as DuckDB writes them
            "SELECT CAST('{\"a\" : 1 , \"b\":[ 1, 2 ]}' AS JSON), typeof(CAST('1' AS JSON))",
            "SELECT '  {\"a\":1}  '::JSON, ' 1 '::JSON, '\"x\"'::JSON, 'true'::JSON, 'null'::JSON, '[1,]'::JSON,"
                    + " 'NaN'::JSON, '1e400'::JSON, NULL::JSON",
            "SELECT TRY_CAST('abc' AS JSON), TRY_CAST('{\"a\":1}' AS JSON), TRY_CAST('\"x\"'::JSON AS INTEGER)",
            "SELECT '{\"a\":1}'::JSON::VARCHAR, '\"x\"'::JSON::VARCHAR, ' [ 1 ] '::JSON::VARCHAR,"
                    + " '1.50'::JSON::VARCHAR",
            "SELECT '1'::JSON::INTEGER, '1.5'::JSON::INTEGER, '2.5'::JSON::INTEGER, '\"7\"'::JSON::INTEGER,"
                    + " 'true'::JSON::INTEGER, '1.5'::JSON::DOUBLE, '\"1\"'::JSON::DOUBLE, 'null'::JSON::INTEGER",
            "SELECT '1.25'::JSON::DECIMAL(3, 1), '1.35'::JSON::DECIMAL(3, 1), '12345678901234567890'::JSON::HUGEINT,"
                    + " '1e400'::JSON::DOUBLE",
            "SELECT 'true'::JSON::BOOLEAN, '\"yes\"'::JSON::BOOLEAN, '2'::JSON::BOOLEAN, '0.5'::JSON::BOOLEAN,"
                    + " '\"2026-01-02\"'::JSON::DATE, '\"03:04:05\"'::JSON::TIME, '\"1 day\"'::JSON::INTERVAL",
            "SELECT '\"00000000-0000-0000-0000-000000000001\"'::JSON::UUID, '\"2026-01-02 03:04:05\"'::JSON::TIMESTAMP",
            "SELECT 1::JSON, 1.5::JSON, true::JSON, 1.25::DECIMAL(5, 2)::JSON,"
                    + " 1.000::DECIMAL(16, 3)::JSON, 10::DECIMAL(4, 0)::JSON",
            "SELECT (0.1::DOUBLE + 0.2::DOUBLE)::JSON, 1e20::DOUBLE::JSON, 1e21::DOUBLE::JSON, 1e-7::DOUBLE::JSON,"
                    + " 0.1::FLOAT::JSON, (-0.0)::DOUBLE::JSON, 'NaN'::DOUBLE::JSON, 5e-324::DOUBLE::JSON",
            "SELECT DATE '2026-01-02'::JSON, TIMESTAMP '2026-01-02 03:04:05.5'::JSON, TIME '03:04:05.123'::JSON,"
                    + " INTERVAL 90 MINUTE::JSON, '\\x01AB'::BLOB::JSON,"
                    + " uuid '00000000-0000-0000-0000-000000000001'::JSON",
            "SELECT [1, NULL, 3]::JSON, {'a': 1, 'b': [true]}::JSON, MAP {'k': 1, 'l': 2}::JSON, MAP {1: 'x'}::JSON,"
                    + " ['x', NULL]::JSON, {'a b': 'h\u00e9'}::JSON",
            "SELECT a::JSON, c::JSON, [a, a]::JSON, {'b': b}::JSON FROM t ORDER BY a",
            "SELECT ['a\"b\\c\n\u0001\u001f\u007f\u2028']::JSON",
            // JSON: arrows, paths, functions, nested casts, comparisons
            "SELECT id, j->'a', j->>'a', j->0, j->>0 FROM js ORDER BY id",
            "SELECT j->'$.a', j->>'$.a', j->'b', j->'$.b[2].c', j->>'$.b[2].c', j->'s', j->>'s', j->'n', j->>'n',"
                    + " j->'t', j->>'f' FROM js WHERE id = 1",
            "SELECT j->'missing', j->>'missing', j->'$.b[9]', j->'$.a.x', j->'/b/2/c', j->>'/b/0', j->'/a'"
                    + " FROM js WHERE id = 1",
            "SELECT j->'$[0]', j->'$[#-1]', j->>'$[#-1]', j->(-1), j->'/0', j->'$[-3]', j->'$[#]', j->'0'"
                    + " FROM js WHERE id = 2",
            "SELECT j->'$.\"a b\"', j->'a b', j->'a'->'x', j->'a'->>'x', j->'$.a'->'$.x', j->'$.a b'"
                    + " FROM js WHERE id = 7",
            "SELECT id, j->'$', j->>'$', j->'' FROM js ORDER BY id",
            "SELECT j->['a', 'f'], j->>['a', 'f'] FROM js WHERE id = 1",
            "SELECT s->'a', s->>'a', json_extract(s, '$.a') FROM js WHERE id = 7",
            "SELECT '{\"a\":1}'->'a', '{\"a\":1}'->>'a', '{\"a\": { \"x\" : [ 1 , 2 ] }}'->'a', '[ 1 , 2 ]'->'$',"
                    + " '{\"a\": { \"x\" : [ 1 , 2 ] }}'->>'a'",
            "SELECT '{\"a\": 1e5}'->'a', '{\"a\": 1.0}'->>'a', '{\"a\": -0}'->'a', '{\"a\": 0.10}'->'a',"
                    + " '{\"a\": 12345678901234567890123}'->'a', '{\"a\": NaN}'->>'a', '{\"a\": -0.0}'->>'a'",
            "SELECT '{\"a\": \"\\u0001\\/\\ud83d\\ude00\"}'->'a', '[\"a\\\"b\"]'->>0, '{\"a\":1,\"a\":2}'->>'a',"
                    + " '{\"\u00e9\":1}'->'\u00e9', '{\"A\":1}'->'a', '{\"a.b\":1}'->'a.b'",
            "SELECT '{\"\":1,\"/\":2,\"~\":3}'->'/', '{\"\":1,\"/\":2,\"~\":3}'->'/~1',"
                    + " '{\"\":1,\"/\":2,\"~\":3}'->'/~0', '[[1,2],[3]]'->'/0/1', '{\"a\":[1]}'->'/a/01',"
                    + " '{\"a\":1}'->'/a/'",
            "SELECT id FROM js WHERE j ->> 'a' = '1'",
            "SELECT j ->> 'a' = '1', j ->> 'a' LIKE '1%', j ->> 'a' IN ('1'), j ->> 'a' IS NULL, j ->> 'a' || 'x',"
                    + " j -> 'b' ->> 0 || 'x', j ->> 'a' BETWEEN '0' AND '2', j -> 'b' ->> 0 = '1'"
                    + " FROM js WHERE id = 1",
            "SELECT (j ->> 'a')::INTEGER + 1, (j -> 'a')::INTEGER + 1, j -> 'b' -> 2 ->> 'c' FROM js WHERE id = 1",
            "SELECT json_extract(j, 'a'), json_extract(j, '$.b'), json_extract_string(j, '$.s'),"
                    + " json_extract_path(j, 'a'), json_extract_path_text(j, 's') FROM js WHERE id = 1",
            "SELECT json_extract(j, ['$.a', '$.s']), json_extract_string(j, ['$.a', '$.s']), json_extract(j, -1)"
                    + " FROM js WHERE id = 1",
            "SELECT json_exists(j, '$.a'), json_exists(j, '$.n'), json_exists(j, '$.zz'), json_exists(j, NULL)"
                    + " FROM js WHERE id = 1",
            "SELECT id, json_type(j), json_array_length(j)::BIGINT, json_keys(j), json_valid(s), json_valid(j)"
                    + " FROM js ORDER BY id",
            "SELECT json_type(j, '$.a'), json_type(j, '$.f'), json_type(j, '$.s'), json_type(j, '$.t'),"
                    + " json_type(j, '$.n'), json_type(j, '$.zz'), json_type(j, '$.b') FROM js WHERE id = 1",
            "SELECT json_type('18446744073709551615'), json_type('-1'), json_type('1e3'), json_type('1.0'),"
                    + " json_type('null'), json_valid('{'), json_valid('[1,]'), json_valid(NULL)",
            "SELECT json_array_length(j, '$.b')::BIGINT, json_array_length(j, '$.a')::BIGINT,"
                    + " json_array_length(j, '$.zz')::BIGINT, json_keys(j, '$.a'), json_keys(j, '$.zz') FROM js"
                    + " WHERE id = 1",
            "SELECT json_keys('{\"a\":1,\"a\":2}'), json_keys(j, '$.a') FROM js WHERE id = 7",
            "SELECT json_object('a', 1, 'b', 'x', 'c', NULL, 'd', [1, 2], 'e', {'f': 1.5}), json_object(),"
                    + " json_array(), json_array(1, 'x', NULL, true, 2.5, [1], {'a': 1})",
            "SELECT json_object('a', '{\"x\": 1}'::JSON), json_array('[1]'::JSON, '[1]'), json_object('a', 1, 'a', 2),"
                    + " json_object('a', 1.5::DOUBLE, 'b', DATE '2026-01-02', 'd', NULL::JSON)",
            "SELECT to_json(1), to_json('x'), to_json(true), to_json(1.5), to_json([1, NULL, 3]),"
                    + " to_json({'a': 1, 'b': [true]}), to_json(MAP {'k': 1}), json_quote('x'), array_to_json([1, 2]),"
                    + " row_to_json({'a': 1}), to_json(NULL)",
            "SELECT to_json(j), json(s), json(j) FROM js WHERE id = 7",
            "SELECT json('{ \"a\" : 1 }'), json(' [1, 2,] '), json('\"\\u00e9\"')",
            "SELECT '[1, 2, null]'::JSON::INTEGER[], '[1, \"x\", null, [2], {\"a\":1}]'::JSON::VARCHAR[],"
                    + " '[[1], []]'::JSON::INTEGER[][], '[1, 2]'::JSON::JSON[]",
            "SELECT '{\"a\": 1, \"b\": \"x\"}'::JSON::STRUCT(a INTEGER, b VARCHAR),"
                    + " '{\"a\": [1, 2]}'::JSON::STRUCT(a INTEGER[]), '{\"a\":{\"b\":1}}'::JSON::STRUCT(a JSON)",
            "SELECT 'null'::JSON::INTEGER[], '{\"a\": null}'::JSON::STRUCT(a INTEGER),"
                    + " TRY_CAST('{\"a\":1}'::JSON AS STRUCT(b INTEGER)), TRY_CAST('[1, \"x\"]'::JSON AS INTEGER[])",
            "SELECT id FROM js WHERE j = '42' ORDER BY id",
            "SELECT id FROM js WHERE j = '{\"a b\": 2, \"a\": {\"x\": 1}}' OR j = '{\"a b\":2,\"a\":{\"x\":1}}'",
            "SELECT id FROM js WHERE j IN ('42', '\"str\"') ORDER BY id",
            "SELECT id FROM js WHERE j LIKE '%a%' ORDER BY id",
            "SELECT id FROM js WHERE j ILIKE 'N%' ORDER BY id",
            "SELECT '{\"a\":1}'::JSON = '{\"a\":1}', '{\"a\":1}'::JSON = '{ \"a\" : 1 }',"
                    + " '[1,2]'::JSON < '[1,3]'::JSON, '1.0'::JSON = '1'::JSON, '[1,]'::JSON = '[1,]'",
            "SELECT j FROM js ORDER BY j NULLS LAST",
            "SELECT j, count(*) FROM (SELECT j FROM js UNION ALL SELECT j FROM js) GROUP BY j ORDER BY j",
            "SELECT DISTINCT j FROM (VALUES ('{ \"a\":1}'::JSON), ('{\"a\":1}'::JSON), ('{\"a\": 1}')) q(j) ORDER BY j",
            "SELECT typeof(coalesce(j, s)), typeof(coalesce(s, j)), typeof(CASE WHEN id = 1 THEN j ELSE 'x' END),"
                    + " typeof(coalesce(j, 1)), typeof([j, s]), typeof(greatest(j, s)) FROM js WHERE id = 7",
            "SELECT typeof(x), x FROM (SELECT j AS x FROM js WHERE id = 7 UNION ALL SELECT s FROM js WHERE id = 7)"
                    + " ORDER BY 2",
            "SELECT x FROM (SELECT j AS x FROM js WHERE id = 4 UNION ALL SELECT 1) ORDER BY x",
            "SELECT coalesce(j, s) FROM js WHERE id IN (6, 7) ORDER BY id",
            "SELECT min(j), max(j), count(DISTINCT j), max(j->>'a'), count(j) FROM js",
            "SELECT nullif(j, '42'), typeof(nullif(j, '42')) FROM js WHERE id = 4",
            "SELECT length(j), upper(j), j || 'x', substr(j, 1, 3), concat(j, 'x'), replace(j, 'a', 'b'), lower(j),"
                    + " starts_with(j, '{') FROM js WHERE id = 7",
            "SELECT typeof(j || 'x'), typeof(upper(j)), typeof(j -> 'a'), typeof(j ->> 'a') FROM js WHERE id = 7",
            "SELECT 1, count(*) FROM t GROUP BY ALL",
            "SELECT 1, count(*) FROM t WHERE false GROUP BY ALL",
            "SELECT 'x' AS k, count(*) FROM t WHERE false GROUP BY 1",
            "SELECT count(*) FROM t HAVING count(*) > 1",
            "SELECT 0 FROM t HAVING 3",
            "SELECT 0 FROM (SELECT t.* FROM t) AS s1 HAVING (NOT 3)",
            "SELECT 0, 1 FROM t WHERE false HAVING true",
            "SELECT * FROM t GROUP BY ALL",
            "SELECT b, count(*) FROM t GROUP BY b ORDER BY count(*) DESC, b NULLS FIRST",
            "SELECT sum(a) AS s FROM t GROUP BY b ORDER BY s, b",
            "SELECT b, e FROM t GROUP BY b, e HAVING e > 3 OR b = 'x'",
            "SELECT DISTINCT b FROM t",
            "SELECT DISTINCT b, e FROM t ORDER BY ALL",
            "SELECT DISTINCT a % 2 AS p FROM t ORDER BY p DESC",
            "SELECT DISTINCT a + 1 FROM t ORDER BY a + 1",
            "SELECT count(DISTINCT e), sum(DISTINCT e), avg(DISTINCT e), min(DISTINCT e) FROM t",
            "SELECT sum(ALL e), count(ALL b), count(ALL *) FROM t",
            "SELECT DISTINCT count(*) FROM t GROUP BY b",
            // Order and limit
            "SELECT a FROM t ORDER BY a DESC LIMIT 3",
            "SELECT a FROM t ORDER BY a LIMIT 2 OFFSET 2",
            "SELECT a FROM t ORDER BY c DESC NULLS FIRST, a",
            "SELECT -a AS a FROM t ORDER BY a",
            "SELECT -a AS a FROM t ORDER BY t.a",
            "SELECT -a AS b FROM t ORDER BY b",
            "SELECT a + 1 AS k FROM t ORDER BY k + 0 DESC",
            "SELECT b, a FROM t ORDER BY 2 DESC",
            "SELECT a, b FROM t ORDER BY ALL DESC",
            "SELECT a FROM t ORDER BY 1 + 1, a",
            "SELECT count(*) FROM (SELECT a FROM t LIMIT '2')",
            "SELECT count(*) FROM (SELECT a FROM t LIMIT NULL OFFSET 1)",
            "SELECT a FROM t ORDER BY a LIMIT 1 + 1",
            "SELECT a FROM t ORDER BY a LIMIT 1.5",
            // Joins
            "SELECT t.a, f FROM t JOIN u ON t.a = u.a",
            "SELECT * FROM t JOIN u USING (a)",
            "SELECT * FROM t LEFT JOIN u USING (a)",
            "SELECT * FROM t RIGHT JOIN u USING (a)",
            "SELECT * FROM t FULL JOIN u USING (a)",
            "SELECT a, t.a, u.a FROM t FULL JOIN u USING (A)",
            "SELECT t.*, u.* FROM t JOIN u USING (a)",
            "SELECT * FROM t NATURAL JOIN u",
            "SELECT * FROM (SELECT 1 AS x, 2 AS k, 5 AS j) l JOIN (SELECT 3 AS y, 5 AS j, 2 AS k) r USING (j, k)",
            "SELECT t.*, u.f FROM t LEFT JOIN u ON t.a = u.a AND u.f = 'p'",
            "SELECT * FROM t LEFT JOIN u ON t.a = u.a AND t.e > 3",
            "SELECT t.a, u.f FROM t FULL JOIN u ON t.a = u.a AND t.b = 'x'",
            "SELECT t.a, u.f FROM t FULL JOIN u ON u.a = t.a AND u.n > 5",
            "SELECT t.a, u.a FROM t JOIN u ON t.a < u.a",
            "SELECT t.a, u.a FROM t JOIN u ON t.e = u.a",
            "SELECT t.a, u.n FROM t JOIN u ON t.a + 1 = u.a",
            "SELECT t.a, u.n FROM t JOIN u ON t.a = u.a AND t.a <> u.n AND t.b IS NOT NULL",
            "SELECT count(*) FROM t, u",
            "SELECT count(*) FROM t CROSS JOIN u WHERE t.a = u.a",
            "SELECT x.a, y.a FROM t AS x JOIN t AS y ON x.a = y.a + 1",
            "SELECT * FROM t AS x(p, q) WHERE x.p < 3",
            "SELECT t.a, u.f, w.s FROM t JOIN u ON t.a = u.a JOIN w ON u.a = w.s",
            "SELECT t.a, u.f FROM t LEFT JOIN u ON true WHERE t.a = 1",
            "SELECT t.a, u.a FROM t LEFT JOIN u ON u.f = 'p'",
            "SELECT t.a, u.a FROM t LEFT JOIN u ON 1 = 0",
            "SELECT t.a, u.a FROM t RIGHT JOIN u ON t.a = u.a",
            // Conditions of outer joins that are neither keys nor filters of the side without the preserved rows.
            "SELECT t.a, u.a FROM t LEFT JOIN u ON t.a < u.a",
            "SELECT t.a, t.b, u.a, u.f FROM t LEFT JOIN u ON t.a = u.a AND t.b < u.f",
            "SELECT t.a, u.a, u.n FROM t RIGHT JOIN u ON t.a = u.a AND t.e < u.n OR u.n IS NULL",
            "SELECT t.a, t.e, u.a, u.n FROM t FULL JOIN u ON t.a = u.a AND t.e <> u.n",
            "SELECT t.a, u.a FROM t FULL JOIN u ON t.a + u.a = 4 AND t.e > 1",
            "SELECT t.a, u.f FROM t RIGHT JOIN u ON u.f = 'p' AND t.b IS NULL",
            "SELECT * FROM t JOIN u ON t.b = u.f",
            "SELECT t.a, u.f FROM t, u WHERE t.a = u.a AND u.f <> 'q'",
            // Conditions of the WHERE moved into the joins and to the tables
            "SELECT t.a, u.f, w.s FROM t, u, w WHERE t.a = u.a AND u.a = w.s AND t.b <> 'y'",
            "SELECT t.a, u.n FROM t, u WHERE t.a = u.n AND t.k > 10",
            "SELECT t.a, w.s FROM t, w WHERE t.e = w.s",
            "SELECT t.a, u.a FROM t, u WHERE t.a + 1 = u.a OR t.a = u.a",
            "SELECT x.a, y.b FROM t AS x, t AS y WHERE x.k = y.k AND x.a < y.a",
            "SELECT count(*) FROM t, u, w WHERE t.k = 10 AND w.g > 0",
            "SELECT t.a, u.f FROM t LEFT JOIN u ON t.a = u.a WHERE u.f IS NULL AND t.e > 3",
            "SELECT t.a, u.f FROM t RIGHT JOIN u ON t.a = u.a WHERE t.b = 'x' OR u.n > 5",
            "SELECT * FROM (SELECT b, count(*) AS c FROM t GROUP BY b) g, u WHERE g.b <> 'y' AND g.c = u.a",
            "SELECT a, x FROM (SELECT a, a * 2 AS x FROM t UNION ALL SELECT a, n FROM u) s WHERE x > 4",
            "SELECT * FROM (SELECT a, b FROM t ORDER BY a LIMIT 3) s, u WHERE s.a = u.a",
            "SELECT count(*) FROM t AS x JOIN u AS x ON true",
            // Subqueries, WITH
            "SELECT * FROM (SELECT a, b FROM t WHERE a > 2) s WHERE s.a < 6",
            "SELECT * FROM (SELECT 1 AS a, 2 AS a)",
            "SELECT * FROM (SELECT 1 AS a, 2 AS A, 3 AS a_1)",
            "SELECT x FROM (SELECT a AS x FROM t) ORDER BY x DESC",
            "SELECT unnamed_subquery.* FROM (SELECT a FROM t)",
            "SELECT a FROM (SELECT 1 AS a), (SELECT 2 AS b)",
            "WITH s AS (SELECT a, b FROM t WHERE a < 4) SELECT * FROM s JOIN s AS s2 USING (a)",
            "WITH s(x, y) AS (SELECT a, b, c FROM t) SELECT * FROM s",
            "WITH s AS (SELECT 1 AS v), r AS (SELECT v + 1 AS v FROM s) SELECT * FROM r UNION ALL SELECT * FROM s",
            "WITH t AS (SELECT 9 AS z) SELECT * FROM t",
            "SELECT * FROM (WITH q AS (SELECT a FROM t) SELECT max(a) FROM q) z",
            // Common tables that run once: read more than once and computing, or MATERIALIZED
            "WITH r AS (SELECT k, sum(a) AS s FROM t GROUP BY k) SELECT k, s FROM r WHERE s = (SELECT max(s) FROM r)",
            "WITH g AS (SELECT b, count(*) AS c, max(a) AS m FROM t GROUP BY b) "
                    + "SELECT g1.b, g2.c, g3.m FROM g AS g1 JOIN g AS g2 ON g1.b = g2.b JOIN g AS g3 ON g2.b = g3.b",
            "WITH g AS (SELECT k, count(*) AS c FROM t GROUP BY k), "
                    + "h AS (SELECT g1.k, g1.c + g2.c AS d FROM g AS g1 JOIN g AS g2 ON g1.k = g2.k) "
                    + "SELECT * FROM h UNION ALL SELECT * FROM h",
            "WITH top AS (SELECT a, b FROM t ORDER BY a NULLS LAST, b NULLS LAST LIMIT 3) "
                    + "SELECT * FROM top WHERE a > (SELECT min(a) FROM top)",
            "WITH d AS (SELECT DISTINCT b, NULL AS z FROM t) SELECT d1.b, d1.z FROM d AS d1, d AS d2 WHERE d1.b = d2.b",
            "WITH d AS (SELECT DISTINCT NULL AS z FROM t) SELECT z FROM d UNION ALL SELECT 'x' FROM d",
            "WITH m AS MATERIALIZED (SELECT a, b FROM t WHERE a > 1) SELECT b, count(*) FROM m GROUP BY b",
            "WITH g AS NOT MATERIALIZED (SELECT k, count(*) AS c FROM t GROUP BY k) "
                    + "SELECT * FROM g AS g1 JOIN g AS g2 ON g1.k = g2.k",
            "WITH g AS (SELECT k, max(a) AS m FROM t GROUP BY k) "
                    + "SELECT a FROM t WHERE a IN (SELECT m FROM g) AND EXISTS (SELECT 1 FROM g WHERE g.k = t.k)",
            "SELECT * FROM (WITH q AS (SELECT k, count(*) AS c FROM t GROUP BY k) "
                    + "SELECT q1.k, q2.c FROM q AS q1 JOIN q AS q2 ON q1.k = q2.k) z WHERE z.c > 1",
            "WITH g AS (SELECT k, count(*) AS c FROM t GROUP BY k) SELECT * FROM g WHERE c > (SELECT min(c) FROM g) "
                    + "ORDER BY k",
            // Subqueries in expressions
            "SELECT a FROM t WHERE a IN (SELECT a FROM u)",
            "SELECT a FROM t WHERE a NOT IN (SELECT a FROM u)",
            "SELECT a FROM t WHERE a NOT IN (SELECT a FROM u WHERE a IS NOT NULL)",
            "SELECT a FROM t WHERE a IN (SELECT a FROM u WHERE a > 100)",
            "SELECT a FROM t WHERE a NOT IN (SELECT a FROM u WHERE a > 100)",
            "SELECT a, k IN (SELECT a FROM u), k NOT IN (SELECT n FROM u) FROM t",
            "SELECT a, e IN (SELECT n FROM u WHERE n IS NOT NULL) FROM t",
            "SELECT a FROM t WHERE a + 1 IN (SELECT n FROM u) OR b = 'Z'",
            "SELECT a FROM t WHERE b IN (SELECT f FROM u) AND a > 1",
            "SELECT a FROM t WHERE '3' IN (SELECT a FROM u)",
            "SELECT a FROM t WHERE c IN (SELECT a FROM u)",
            "SELECT a FROM t WHERE EXISTS (SELECT * FROM u WHERE n > 50)",
            "SELECT a FROM t WHERE NOT EXISTS (SELECT * FROM u WHERE n > 500)",
            "SELECT a FROM t WHERE NOT EXISTS (SELECT * FROM u)",
            "SELECT a, EXISTS (SELECT 1 FROM u WHERE a > 3) AS x FROM t",
            "SELECT a, CASE WHEN EXISTS (SELECT 1 FROM w) THEN b ELSE 'none' END FROM t",
            "SELECT a FROM t WHERE a > 4 OR NOT EXISTS (SELECT 1 FROM u WHERE a = 2)",
            "SELECT a FROM t WHERE a > (SELECT avg(a) FROM u)",
            "SELECT a FROM t WHERE a = (SELECT max(a) FROM u) OR a = (SELECT min(a) FROM u)",
            "SELECT a, (SELECT max(n) FROM u) - a AS d FROM t",
            "SELECT a, (SELECT n FROM u WHERE a > 3) FROM t",
            "SELECT (SELECT 1), (SELECT 'x' WHERE false)",
            "SELECT a, (SELECT f FROM u ORDER BY n DESC NULLS LAST LIMIT 1) FROM t ORDER BY a",
            "SELECT b, sum(a) FROM t GROUP BY b HAVING sum(a) > (SELECT avg(a) FROM u)",
            "SELECT b, count(*) FROM t GROUP BY b HAVING b IN (SELECT f FROM u) OR b IS NULL",
            "SELECT b, sum(a) / (SELECT sum(a) FROM t) AS share FROM t GROUP BY b ORDER BY b",
            "SELECT count(*), (SELECT count(*) FROM u) FROM t",
            "SELECT DISTINCT (SELECT max(a) FROM u) > a FROM t",
            "SELECT a FROM t WHERE (SELECT count(*) FROM u WHERE n > 1000) = 0",
            "SELECT a FROM t WHERE (a IN (SELECT a FROM u)) IS NULL",
            "SELECT a FROM t WHERE a IN (SELECT DISTINCT a + 0 FROM u UNION SELECT 6)",
            "WITH m AS (SELECT max(a) AS x FROM u) SELECT a FROM t WHERE a < (SELECT x FROM m)",
            "SELECT * FROM (SELECT a FROM t WHERE a IN (SELECT a FROM u)) s WHERE s.a > 1",
            "SELECT a FROM t WHERE a IN (SELECT a FROM u WHERE a IN (SELECT a FROM t WHERE e > 3))",
            // Correlated subqueries
            "SELECT a FROM t WHERE EXISTS (SELECT 1 FROM u WHERE u.a = t.a)",
            "SELECT a FROM t WHERE NOT EXISTS (SELECT 1 FROM u WHERE u.a = t.a AND u.n > 5)",
            "SELECT a, EXISTS (SELECT 1 FROM u WHERE u.a = t.a AND u.f <> t.b) FROM t",
            "SELECT a FROM t WHERE EXISTS (SELECT 1 FROM u WHERE u.a <> t.a AND u.n < t.k)",
            "SELECT a FROM t WHERE EXISTS (SELECT 1 FROM u WHERE u.a = t.a + 1) OR EXISTS (SELECT 1 FROM u"
                    + " WHERE u.a + 1 = t.a)",
            "SELECT a FROM t WHERE EXISTS (SELECT 1 WHERE t.a > 3)",
            "SELECT a FROM t WHERE EXISTS (SELECT DISTINCT f FROM u WHERE u.a = t.a ORDER BY f)",
            "SELECT a, (SELECT count(*) FROM u WHERE u.a = t.a) FROM t",
            "SELECT a, (SELECT count(n) + 1 FROM u WHERE u.a = t.a), (SELECT sum(n) FROM u WHERE u.a = t.a),"
                    + " (SELECT coalesce(max(f), '-') FROM u WHERE u.a = t.a) FROM t",
            "SELECT a, (SELECT count(*) FROM u WHERE u.a = t.e) FROM t",
            "SELECT a FROM t WHERE e < (SELECT count(*) FROM u WHERE u.a = t.a AND t.k > 10)",
            "SELECT a, (SELECT f FROM u WHERE u.a = t.a AND u.f = 'p') FROM t",
            "SELECT a FROM t WHERE a IN (SELECT a FROM u WHERE u.n > t.e)",
            "SELECT a FROM t WHERE a NOT IN (SELECT a FROM u WHERE u.n > t.e)",
            "SELECT a, '3' IN (SELECT a FROM u), NULL IN (SELECT f FROM u), b IN (SELECT NULL) FROM t",
            "SELECT a, a IN (SELECT a FROM u WHERE u.n > t.e), a NOT IN (SELECT a FROM u WHERE u.n < t.k) FROM t",
            "SELECT a, k IN (SELECT n FROM u WHERE u.a = t.a), e NOT IN (SELECT n FROM u WHERE u.a = t.a) FROM t",
            "SELECT b, count(*) FROM t WHERE EXISTS (SELECT 1 FROM u WHERE u.a = t.a) GROUP BY b",
            "SELECT k, count(*) FROM t GROUP BY k HAVING EXISTS (SELECT 1 FROM u WHERE u.n > t.k)",
            "SELECT k, (SELECT max(n) FROM u WHERE u.a * 10 = t.k) FROM t GROUP BY k",
            "SELECT a FROM t WHERE 1 IN (SELECT count(*) FROM u WHERE u.a = t.a GROUP BY f)",
            "SELECT a, (SELECT sum(n) FROM u WHERE u.a = t.a GROUP BY u.a HAVING sum(n) > 10) FROM t",
            "SELECT a FROM t WHERE EXISTS (SELECT 1 FROM u WHERE u.a = t.a AND u.n > (SELECT avg(n) FROM u x"
                    + " WHERE x.f = u.f))",
            "SELECT a FROM t WHERE e = (SELECT max(e) FROM t x WHERE x.k = t.k)",
            "SELECT f FROM u, t WHERE u.a = t.a AND n >= (SELECT min(n) FROM u WHERE a = t.a)",
            "SELECT * FROM (SELECT a FROM t WHERE NOT EXISTS (SELECT 1 FROM u WHERE u.a = t.a)) s",
            // Set operations
            "SELECT a FROM t UNION SELECT a FROM u",
            "SELECT a FROM t UNION ALL SELECT a FROM u ORDER BY a NULLS FIRST",
            "SELECT a FROM t EXCEPT SELECT a FROM u",
            "SELECT a FROM t INTERSECT SELECT a FROM u",
            "SELECT e FROM t EXCEPT ALL SELECT 3",
            "SELECT b FROM t UNION ALL SELECT a FROM t",
            "SELECT 1 AS x UNION ALL SELECT NULL UNION ALL SELECT 2.5",
            "SELECT NULL AS x UNION ALL SELECT DATE '2024-01-01'",
            "SELECT s FROM w UNION ALL SELECT 1",
            "SELECT a AS z FROM t UNION SELECT a FROM u ORDER BY z DESC NULLS LAST",
            "SELECT a FROM t UNION SELECT a FROM u ORDER BY t.a",
            "SELECT 1 UNION SELECT 2 INTERSECT SELECT 2",
            "(SELECT a FROM t ORDER BY a LIMIT 2) UNION ALL (SELECT a FROM u ORDER BY a LIMIT 1)",
            "SELECT s, count(*) FROM (SELECT b AS s FROM t UNION ALL SELECT f FROM u) GROUP BY s",
            "SELECT 1 AS x, 2 AS y EXCEPT SELECT 1, 3",
            // VALUES, no FROM
            "VALUES (1, 'a'), (2, NULL)",
            "SELECT * FROM (VALUES (1), (2.5)) v(x)",
            "SELECT col0 + 1, v.col1 FROM (VALUES (1, 'q'), (NULL, 'r')) v",
            "VALUES (1, 2) ORDER BY 1",
            "SELECT 1 + 1, 'a' || 'b', current_date = today(), now() > TIMESTAMP '2020-01-01 00:00:00'",
            "SELECT count(*), sum(1)",
            // Stars and aliases
            "SELECT * EXCLUDE (b, c) FROM t",
            "SELECT * REPLACE (a * 10 AS a) FROM t",
            "SELECT t.* EXCLUDE (d), u.f FROM t JOIN u ON t.a = u.a",
            "SELECT * EXCLUDE (b, c, d, e, k), count(*) FROM t GROUP BY ALL",
            "SELECT a AS x, x + 1 AS y, y * 2 FROM t",
            "SELECT a AS x FROM t WHERE x > 2",
            "SELECT a AS b FROM t WHERE b = 'x'",
            "SELECT a + 1 AS a FROM t WHERE a = 2",
            "SELECT day, Year + 1, max(hour) FROM (SELECT 1 AS day, 2 AS year, 3 AS hour) GROUP BY ALL",
            // Nested values: fields of structs by name in any case, elements of lists from 1, values of keys.
            "SELECT * FROM n",
            "SELECT id, typeof(s), typeof(l), typeof(m), typeof(ll) FROM n",
            "SELECT id, s.a, s.b, n.s.a, s.name, s.c.x, s.c.tags, s.A, S.B, memory.main.n.s.c.x FROM n",
            "SELECT id, s['a'], s['B'], s['c']['tags'], s.c['tags'][1], struct_extract(s, 'name') FROM n",
            "SELECT id, l[1], l[2], l[-1], l[0], l[10], l[-10], l['1'], l[NULL], ll[1][2], ll[2][1] FROM n",
            "SELECT id, list_extract(l, 1), list_element(l, -2), array_extract(l, 2), l[id - 3] FROM n",
            "SELECT id, m['a'], m['z'], m.b, map_extract(m, 'a'), element_at(m, 'c'), map_extract_value(m, 'b'),"
                    + " map_extract(m, NULL), m[NULL] FROM n",
            "SELECT id, len(l), length(l), array_length(l), array_length(l, 1), len(ll), len(ll[1]) FROM n",
            "SELECT id, list_contains(l, 5), list_has(l, 1.0), array_contains(l, NULL), list_contains(l, '2'),"
                    + " array_has(s.c.tags, 'y'), list_contains(ll, [3]) FROM n",
            "SELECT id, list_sort(l), list_sort(l, 'DESC'), list_sort(l, 'asc', 'nulls first'),"
                    + " list_sort(l, 'DESCENDING', 'NULLS_LAST'), list_reverse_sort(l), array_sort(ll),"
                    + " array_reverse_sort(l, 'NULLS FIRST') FROM n",
            "SELECT [1, 2, 3], [1, 2.5], ['a', NULL], [[1], [2, 3]], [DATE '2024-01-01', '2024-01-02'], ARRAY[1, 2],"
                    + " [1::TINYINT, 300], [2.5, 1], list_value(4, 5)",
            "SELECT {'a': 1, 'b': 'x'}, {a: 1}, {\"x y\": [1]}, struct_pack(k := 1, v := 'z'), {'n': NULL::INT},"
                    + " {'Ab': 1}.ab, ({'a': {'b': 2}}).a.b",
            "SELECT MAP {'k': 1, 'j': 2}, MAP {1: 'a'}, map(['x', 'y'], [1.5, 2.5]), MAP {'a': [1]}",
            "SELECT typeof([1, 2.5]), typeof({'a': 1, 'select': 2}), typeof(MAP {'k': 1}), typeof([[1], [2.5]]),"
                    + " typeof({'a': 1, 'x y': 2}), typeof(['a', 1])",
            "SELECT ([10, 20, 30])[2], [10, 20][1], 'abc'[2], 'abc'[0], 'abc'[-1], 'abc'[5], ({'a': 1}).a,"
                    + " ({'a': 1})['a'], (MAP {'k': 2})['k'], (MAP {1: 'x'})['1']",
            "SELECT id FROM n WHERE s.a > 0 ORDER BY s.a DESC",
            "SELECT id FROM n WHERE list_contains(l, 5) OR m['a'] = 1 OR s.c.tags[1] = 'x'",
            "SELECT s.b, count(*), sum(s.a), list(id ORDER BY id) FROM n GROUP BY s.b",
            "SELECT s.c.x AS x, count(*) FROM n GROUP BY x",
            "SELECT l, count(*) FROM n GROUP BY l",
            "SELECT id, l FROM n ORDER BY l NULLS FIRST, id",
            "SELECT id, l = [3, 1, 2], l <> [7], l IN ([7], [3, 1, 2]), l < [5], m = MAP {'b': 9}, ll = [[7, 8, 9]],"
                    + " s.c = {'x': 1.5, 'tags': ['x', 'y']} FROM n",
            "SELECT id, CAST(l AS BIGINT[]), l::VARCHAR[], CAST(s AS STRUCT(a BIGINT, b VARCHAR)),"
                    + " CAST(s.c AS STRUCT(TAGS VARCHAR[], z INTEGER)), TRY_CAST(['1', 'x'] AS INTEGER[]),"
                    + " CAST([1.5] AS INTEGER[]), CAST(s AS VARCHAR) FROM n",
            "SELECT CAST([] AS DATE[]), TRY_CAST([] AS VARCHAR[][]), CAST([] AS STRUCT(a INTEGER, b DATE)[]), [] AS e",
            "SELECT id, coalesce(l, [0]), CASE WHEN id > 2 THEN l ELSE [1.5] END, if(id = 1, s.c, NULL),"
                    + " coalesce(s.c, {'x': 1, 'tags': ['z']}) FROM n",
            "SELECT CASE WHEN true THEN {'a': 1} ELSE {'b': 2} END, coalesce({'a': 1}, {'A': 2.5}),"
                    + " greatest([1, 2], [1, 3]), least({'a': 1}, {'a': 0}), {'a': 1} = {'a': 1, 'b': NULL}",
            "SELECT list(s.a ORDER BY id), list(l ORDER BY id), min(l), max(l), count(s), count(DISTINCT l) FROM n",
            "SELECT id, l FROM n UNION ALL SELECT 9, [2.5]",
            "SELECT * FROM (VALUES ([1], {'a': 1}), ([2.5], {'a': 2})) v(x, y)",
            "SELECT t.x.a, x.a, t.x['a'] FROM (SELECT {'a': 7} AS x) t",
            "SELECT s.a FROM (SELECT {'a': 1} AS s) s",
            "SELECT t.a FROM (SELECT {'a': 1} AS t, 5 AS a) t",
            "SELECT s.s, s.s.s FROM (SELECT {'s': 1} AS s) s",
            "SELECT x.b.c, x['b']['c'], x.b['c'], x['b'].c FROM (SELECT {'a': 1, 'b': {'c': 2}} AS x) t",
            "SELECT id, s.c.tags[1] || '!', upper(s.b), l[1] + l[2], s.a * 2 FROM n WHERE id <> 2",
            // unnest in the select list: one row per element, none for an empty or NULL list.
            "SELECT id, unnest(l) FROM n",
            "SELECT id, unnest(l) AS x FROM n ORDER BY id, x NULLS FIRST",
            "SELECT id, unnest(l) + 1, unnest(l) * 2 FROM n WHERE id > 1",
            "SELECT id, unnest(ll) FROM n",
            "SELECT id, unnest(ll[1]) FROM n",
            "SELECT id, unnest(s.c.tags) AS tag FROM n",
            "SELECT unnest(s) FROM n",
            "SELECT unnest(s) AS z, id FROM n ORDER BY 5",
            "SELECT id, unnest(s.c), unnest(l) FROM n",
            "SELECT unnest([1, 2, 3]) AS x, 'x'",
            "SELECT unnest(NULL)",
            "SELECT unnest([])",
            "SELECT unnest({'a': 1, 'name': 'x'})",
            "SELECT count(*), unnest([1, 2]) FROM n",
            "SELECT s.b, unnest(list(id ORDER BY id)) FROM n GROUP BY s.b",
            "SELECT DISTINCT unnest(l) FROM n",
            "SELECT unnest(l) AS x FROM n ORDER BY x DESC LIMIT 3",
            "SELECT id, unnest(l) FROM n ORDER BY unnest(l), id",
            "SELECT id FROM n ORDER BY unnest(l), id",
            "SELECT coalesce(unnest(l), 0) FROM n",
            "SELECT unnest(CASE WHEN id = 1 THEN l END) FROM n",
            "SELECT unnest(l::BIGINT[]) FROM n",
            "SELECT unnest(l) FROM n UNION ALL SELECT 9",
            // unnest in FROM: after other items, it reads their columns.
            "SELECT * FROM n, unnest(n.l) ORDER BY id",
            "SELECT id, x FROM n, unnest(n.l) AS u(x)",
            "SELECT id, u.x FROM n, unnest(l) AS u(x, y)",
            "SELECT id, u.unnest FROM n, unnest(l) AS u",
            "SELECT id, unnest.unnest FROM n, unnest(l)",
            "SELECT id, y FROM n CROSS JOIN unnest(n.ll) AS u(y)",
            "SELECT id, x FROM n JOIN unnest(n.l) AS u(x) ON x > n.id",
            "SELECT id, x FROM n, LATERAL unnest(n.l) AS u(x)",
            "SELECT id, x, y FROM n, unnest(n.l) AS u(x), unnest(n.ll) AS w(y)",
            "SELECT * FROM n, unnest(NULL::INTEGER[]) AS u(x)",
            "SELECT * FROM unnest([1, 2, 3])",
            "SELECT * FROM unnest([1, 2, 3]) AS u(x) WHERE x > 1",
            "SELECT * FROM unnest([{'a': 1}, {'a': 2}])",
            "SELECT * FROM unnest([])",
            "SELECT x, y FROM unnest([1, 2]) AS u(x), unnest([x, x * 10]) AS w(y)",
            "SELECT * FROM unnest([1, 2]) AS u(x) JOIN t ON t.a = u.x",
            "SELECT * FROM t RIGHT JOIN unnest([1, 9]) AS u(x) ON t.a = u.x",
            "SELECT x, count(*) FROM n, unnest(n.l) AS u(x) GROUP BY x",
            "SELECT tag, list(id ORDER BY id) FROM n, unnest(n.s.c.tags) AS u(tag) GROUP BY tag",
            "WITH c AS (SELECT [1, 2] AS l) SELECT * FROM c, unnest(c.l) AS u(x)",
            "SELECT * FROM (SELECT id, l FROM n) t, unnest(t.l)",
            // Window functions; an order with ties leaves only results that do not depend on the order of peers.
            "SELECT a, k, row_number() OVER (PARTITION BY k ORDER BY a DESC), rank() OVER (ORDER BY k),"
                    + " dense_rank() OVER (ORDER BY k), percent_rank() OVER (ORDER BY k),"
                    + " cume_dist() OVER (ORDER BY k), ntile(4) OVER (ORDER BY a) FROM t",
            "SELECT a, lag(a) OVER (ORDER BY a), lead(a, 2, -1) OVER (ORDER BY a), lag(b, -1) OVER (ORDER BY a),"
                    + " first_value(c) OVER (ORDER BY a), last_value(c) OVER (ORDER BY a),"
                    + " nth_value(b, 2) OVER (ORDER BY a) FROM t",
            "SELECT a, sum(a) OVER (ORDER BY a ROWS BETWEEN 1 PRECEDING AND 1 FOLLOWING), avg(c) OVER (PARTITION BY k),"
                    + " count(*) OVER (), count(c) OVER (ORDER BY a), min(b) OVER (ORDER BY a DESC),"
                    + " max(d) OVER (PARTITION BY k ORDER BY a) FROM t",
            "SELECT k, sum(a), sum(sum(a)) OVER (ORDER BY k), rank() OVER (ORDER BY count(*) DESC, k) FROM t"
                    + " GROUP BY k",
            "SELECT sum(count(*)) OVER () FROM t",
            "SELECT b, count(*), sum(count(*)) OVER (), row_number() OVER (ORDER BY b) FROM t GROUP BY b"
                    + " HAVING count(*) > 1 QUALIFY row_number() OVER (ORDER BY b) < 3",
            "SELECT a, b, row_number() OVER w, sum(a) OVER w FROM t WINDOW w AS (PARTITION BY b ORDER BY a)",
            "SELECT a, k FROM t QUALIFY row_number() OVER (PARTITION BY k ORDER BY a DESC) = 1",
            "SELECT a, row_number() OVER (ORDER BY a) AS rn, rn * 10 FROM t QUALIFY rn % 2 = 0 ORDER BY rn DESC",
            "SELECT a, d, count(*) OVER (ORDER BY d RANGE BETWEEN INTERVAL 1 YEAR PRECEDING AND CURRENT ROW),"
                    + " count(*) OVER (ORDER BY d RANGE BETWEEN 3 PRECEDING AND 60 FOLLOWING) FROM t",
            "SELECT a, e, sum(a) OVER (ORDER BY e RANGE BETWEEN 1 PRECEDING AND CURRENT ROW),"
                    + " sum(a) OVER (ORDER BY c DESC RANGE BETWEEN 1.5 PRECEDING AND 0.5 FOLLOWING),"
                    + " sum(a) OVER (ORDER BY e RANGE BETWEEN 200 PRECEDING AND '1' FOLLOWING) FROM t",
            "SELECT ts, max(m) OVER (ORDER BY ts RANGE BETWEEN INTERVAL 1 DAY PRECEDING AND INTERVAL 30 MINUTE"
                    + " FOLLOWING), count(*) OVER (ORDER BY ts DESC RANGE BETWEEN INTERVAL 3 MONTH PRECEDING AND"
                    + " CURRENT ROW) FROM w",
            "SELECT a, sum(a) OVER (ORDER BY k GROUPS BETWEEN 1 PRECEDING AND CURRENT ROW EXCLUDE GROUP),"
                    + " sum(a) OVER (ORDER BY k ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING EXCLUDE TIES),"
                    + " sum(a) OVER (ORDER BY a ROWS BETWEEN 1.5 PRECEDING AND CURRENT ROW EXCLUDE CURRENT ROW) FROM t",
            "SELECT a, sum(a) FILTER (WHERE a > 2) OVER (ORDER BY a), count(*) FILTER (WHERE b = 'x') OVER (),"
                    + " string_agg(b, '-' ORDER BY a DESC) OVER (PARTITION BY k), sum(DISTINCT k) OVER (),"
                    + " list(a ORDER BY a) OVER (PARTITION BY b) FROM t",
            "SELECT a, first_value(c IGNORE NULLS) OVER (ORDER BY a DESC), lag(c IGNORE NULLS) OVER (ORDER BY a),"
                    + " lag(a, 1.5) OVER (ORDER BY a), ntile(2.7) OVER (ORDER BY a), lag(a, '1') OVER (ORDER BY a),"
                    + " lag(e, 1, 0.5) OVER (ORDER BY a) FROM t",
            "SELECT h, g, sum(h) OVER (ORDER BY g), avg(m) OVER (ORDER BY g ROWS 1 PRECEDING), sum(m) OVER (),"
                    + " sum(s) OVER (ORDER BY ts RANGE BETWEEN INTERVAL 2 DAY PRECEDING AND CURRENT ROW) FROM w",
            // As in DuckDB, first and last over a window are first_value and last_value; arbitrary stays an aggregate.
            "SELECT a, first(c IGNORE NULLS) OVER (ORDER BY a), last(c) OVER (ORDER BY a ROWS BETWEEN CURRENT ROW AND"
                    + " 1 FOLLOWING), arbitrary(c) FILTER (WHERE a > 1) OVER (ORDER BY a) FROM t",
            "SELECT DISTINCT k, count(*) OVER (PARTITION BY k) FROM t ORDER BY 1",
            "SELECT a FROM t ORDER BY row_number() OVER (ORDER BY c DESC), a",
            "SELECT a, b AS x, row_number() OVER (PARTITION BY x ORDER BY a), (SELECT max(n) FROM u), unnest([1, 2])"
                    + " FROM t",
            "SELECT b, max(a) OVER (PARTITION BY b) FROM t WHERE a > 1 ORDER BY 1 LIMIT 3",
            // Over a window, DuckDB takes a literal in the order of an aggregate, which it rejects elsewhere.
            "SELECT a, count(a ORDER BY 'x') OVER (), max(a ORDER BY NULL) OVER (PARTITION BY k),"
                    + " sum(a ORDER BY -1.5) OVER () FROM t",
            "SELECT a, first_value(upper(b) IGNORE NULLS) OVER (ORDER BY a), lag(c, 1, abs(c) IGNORE NULLS)"
                    + " OVER (ORDER BY a) FROM t",
            "SELECT a, k, count(*) OVER (PARTITION BY ((a % 2)), k), count(*) OVER w FROM t"
                    + " WINDOW w AS (PARTITION BY (k, a > 2))");

    /** Texts that must not bind, with the start of FyrQL's message; DuckDB rejects them as well. */
    static final List<Map.Entry<String, String>> ERRORS = List.of(
            Map.entry("SELECT regexp_matches('x y', 'x', NULL)", "Regex options field must not be NULL"),
            Map.entry("SELECT regexp_full_match('x y', 'x', CAST(NULL AS VARCHAR))",
                    "Regex options field must not be NULL"),
            Map.entry("SELECT j->'$.' FROM js", "JSON path error near '.'"),
            Map.entry("SELECT j->'$x' FROM js", "JSON path error near 'x'"),
            Map.entry("SELECT j->'$[ 0 ]' FROM js", "JSON path error near '[ 0 ]'"),
            Map.entry("SELECT j->'$[#+1]' FROM js", "JSON path error near '#+1]'"),
            Map.entry("SELECT j->'$.\"\"' FROM js", "JSON path error near '.\"\"'"),
            Map.entry("SELECT 'abc'->'a'", "Malformed JSON at byte 0 of input: unexpected character."),
            Map.entry("SELECT json_object('a')", "json_object() requires an even number of arguments"),
            Map.entry("SELECT json_object(1, 2)",
                    "json_object() keys must be VARCHAR, add an explicit cast to argument \"1\""),
            Map.entry("SELECT '{\"a\":1}'::JSON::STRUCT(b INTEGER)", "Object {\"a\":1} has unknown key \"a\""),
            Map.entry("SELECT '{\"a\": 1}'::JSON::STRUCT(a INTEGER, b VARCHAR)",
                    "Object {\"a\":1} does not have key \"b\""),
            Map.entry("SELECT '[1, 2]'::JSON::STRUCT(a INTEGER)", "Expected OBJECT, but got ARRAY: [1,2]"),
            Map.entry("SELECT '{\"a\":1}'::JSON::INTEGER[]", "Expected ARRAY, but got OBJECT: {\"a\":1}"),
            Map.entry("SELECT '1'::JSON::INTEGER[]", "Expected ARRAY, but got UBIGINT: 1"),
            Map.entry("SELECT '{\"a\":\"x\"}'::JSON::STRUCT(a INTEGER)", "Failed to cast value to numerical: \"x\""),
            Map.entry("SELECT id FROM js WHERE j = s", "Malformed JSON at byte 0 of input: unexpected character."),
            Map.entry("SELECT j + 1 FROM js", "No operator + for JSON and INTEGER"),
            Map.entry("SELECT 'abc'::JSON", "Malformed JSON at byte 0 of input: unexpected character.  Input: \"abc\""),
            Map.entry("SELECT '{\"a\":1'::JSON", "Malformed JSON at byte 6 of input: unexpected end of data."),
            Map.entry("SELECT ''::JSON", "Malformed JSON at byte 0 of input: input length is 0."),
            Map.entry("SELECT '\"x\"'::JSON::INTEGER", "Failed to cast value to numerical: \"x\""),
            Map.entry("SELECT '[1]'::JSON::INTEGER", "Failed to cast value to numerical: [1]"),
            Map.entry("SELECT '300'::JSON::TINYINT", "Failed to cast value to numerical: 300"),
            Map.entry("SELECT x FROM t", "Referenced column \"x\" not found in FROM clause!"),
            Map.entry("SELECT a FROM t JOIN u ON t.a = u.a", "Ambiguous reference to column name \"a\""),
            Map.entry("SELECT a FROM t LIMIT a", "Referenced column \"a\" was not found because the FROM clause"),
            Map.entry("SELECT b, count(*) FROM t GROUP BY a", "column \"b\" must appear in the GROUP BY clause"),
            Map.entry("SELECT a FROM t HAVING a > 1", "column \"a\" must appear in the GROUP BY clause"),
            Map.entry("SELECT a FROM t GROUP BY a ORDER BY b", "column \"b\" must appear in the GROUP BY clause"),
            Map.entry("SELECT * FROM t GROUP BY a", "column \"b\" must appear in the GROUP BY clause"),
            Map.entry("SELECT a FROM t WHERE count(*) > 1", "WHERE clause cannot contain aggregates!"),
            Map.entry("SELECT sum(count(*)) FROM t", "aggregate function calls cannot be nested"),
            Map.entry("SELECT a + count(*), b FROM t GROUP BY ALL", "Cannot mix aggregates with non-aggregated"),
            Map.entry("SELECT *", "SELECT * expression without FROM clause!"),
            Map.entry("SELECT * EXCLUDE (z) FROM t", "Column \"z\" in EXCLUDE list not found in FROM clause"),
            Map.entry("SELECT * REPLACE (1 AS z) FROM t", "Column \"z\" in REPLACE list not found in FROM clause"),
            Map.entry("SELECT t.a FROM t AS x", "Referenced table \"t\" not found! Candidate tables: \"x\""),
            Map.entry("SELECT * FROM t, t", "Ambiguous reference to table \"t\""),
            Map.entry("SELECT a FROM t ORDER BY 3", "ORDER term out of range - should be between 1 and 1"),
            Map.entry("SELECT a FROM t LIMIT -1", "LIMIT/OFFSET cannot be negative"),
            Map.entry("SELECT 1, 2 UNION ALL SELECT 3", "Set operations can only apply to expressions with the same"),
            Map.entry("SELECT a FROM t UNION SELECT a FROM u ORDER BY a + 1", "Could not ORDER BY column"),
            Map.entry("SELECT * FROM (VALUES (1, 2)) t(x, y, z)", "table \"t\" has 2 columns available but 3"),
            Map.entry("WITH x AS (SELECT 1 AS a), x AS (SELECT 2 AS a) SELECT * FROM x", "Duplicate CTE name \"x\""),
            Map.entry("WITH y AS (SELECT a + 1 AS b FROM x), x AS (SELECT 1 AS a) SELECT * FROM y",
                    "Table with name x does not exist"),
            Map.entry("SELECT * FROM t NATURAL JOIN (SELECT 1 AS z)", "No columns found to join on in NATURAL JOIN"),
            Map.entry("SELECT * FROM t JOIN u USING (z)", "Column \"z\" does not exist on left side of join!"),
            Map.entry("SELECT * FROM t JOIN u USING (b)", "Column \"b\" does not exist on right side of join!"),
            Map.entry("SELECT string_agg(b, b) FROM t", "Separator argument to StringAgg must be a constant"),
            Map.entry("SELECT string_agg(b, 1) FROM t", "No function matches string_agg(VARCHAR, INTEGER)"),
            Map.entry("SELECT stddev(b) FROM t", "No function matches stddev(VARCHAR)"),
            Map.entry("SELECT corr(b, a) FROM t", "No function matches corr(VARCHAR, INTEGER)"),
            Map.entry("SELECT covar_pop(d, c) FROM t", "No function matches covar_pop(DATE, DOUBLE)"),
            Map.entry("SELECT corr(c) FROM t", "No function matches corr(DOUBLE)"),
            Map.entry("SELECT regr_slope(c, a, e) FROM t", "No function matches regr_slope(DOUBLE, INTEGER, TINYINT)"),
            Map.entry("SELECT arg_min(a) FROM t", "No function matches arg_min(INTEGER)"),
            Map.entry("WITH RECURSIVE r(n) AS (SELECT 1 UNION SELECT n + 1 FROM r WHERE n < 3 UNION SELECT n + 10"
                    + " FROM r WHERE n < 3) SELECT * FROM r", "Circular reference to CTE \"r\""),
            Map.entry("WITH RECURSIVE r(n) AS (SELECT n FROM r UNION ALL SELECT 1) SELECT * FROM r",
                    "Circular reference to CTE \"r\", use WITH RECURSIVE to use recursive CTEs."),
            Map.entry("WITH RECURSIVE r(n) AS (SELECT 1 EXCEPT SELECT n + 1 FROM r) SELECT * FROM r",
                    "Circular reference to CTE \"r\""),
            Map.entry("WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 3 ORDER BY n LIMIT 1)"
                    + " SELECT * FROM r", "LIMIT or OFFSET in a recursive query is not allowed"),
            Map.entry("WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT n + 1, 2 FROM r WHERE n < 3) SELECT * FROM r",
                    "Set operations can only apply to expressions with the same number of result columns"),
            Map.entry("WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT 'x' FROM r WHERE n < 3) SELECT * FROM r",
                    "Could not convert string 'x' to an integer"),
            // Without RECURSIVE a common table does not see itself.
            Map.entry("WITH r(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 3) SELECT * FROM r",
                    "Table with name r does not exist"),
            Map.entry("SELECT * FROM u RIGHT JOIN LATERAL (SELECT b FROM t WHERE t.a = u.a) q ON true",
                    "The combining JOIN type must be INNER or LEFT for a LATERAL reference"),
            Map.entry("SELECT * FROM u FULL JOIN LATERAL (SELECT b FROM t WHERE t.a = u.a) q ON true",
                    "The combining JOIN type must be INNER or LEFT for a LATERAL reference"),
            Map.entry("SELECT * FROM (SELECT q.a) r, (SELECT 1 AS a) q", "Referenced table \"q\" not found!"),
            Map.entry("SELECT quantile_cont(c, 1.5) FROM t", "QUANTILE can only take parameters in the range [-1, 1]"),
            Map.entry("SELECT quantile_cont(c, a) FROM t", "QUANTILE can only take constant parameters"),
            Map.entry("SELECT quantile_cont(c, NULL) FROM t", "QUANTILE argument must not be NULL"),
            Map.entry("SELECT quantile_cont(c, [0.5, NULL]) FROM t", "QUANTILE parameter cannot be NULL"),
            Map.entry("SELECT quantile_cont(c, [0.75, -0.25]) FROM t",
                    "QUANTILE parameters must have consistent signs"),
            Map.entry("SELECT quantile_cont(c, 'NaN'::DOUBLE) FROM t", "QUANTILE parameter cannot be NaN"),
            Map.entry("SELECT quantile_cont(b, 0.5) FROM t",
                    "No function matches quantile_cont(VARCHAR, DECIMAL(2,1))"),
            Map.entry("SELECT quantile_cont(c) FROM t", "No function matches quantile_cont(DOUBLE)"),
            Map.entry("SELECT quantile_cont(c, '0.5') FROM t", "No function matches quantile_cont(DOUBLE, VARCHAR)"),
            Map.entry("SELECT percentile_cont(1.5) WITHIN GROUP (ORDER BY c) FROM t",
                    "PERCENTILEs can only take parameters in the range [0, 1]"),
            Map.entry("SELECT percentile_cont(-0.5) WITHIN GROUP (ORDER BY c) FROM t",
                    "PERCENTILEs can only take parameters in the range [0, 1]"),
            Map.entry("SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY c, a) FROM t",
                    "Cannot use multiple ORDER BY clauses with WITHIN GROUP"),
            Map.entry("SELECT percentile_cont(0.5, 0.2) WITHIN GROUP (ORDER BY c) FROM t",
                    "Wrong number of arguments for PERCENTILE_CONT"),
            Map.entry("SELECT sum(1) WITHIN GROUP (ORDER BY c) FROM t", "Unknown ordered aggregate \"sum\"."),
            Map.entry("SELECT percentile_cont(c, 0.5) FROM t", "Function with name percentile_cont does not exist"),
            Map.entry("SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY c) OVER () FROM t",
                    "Not supported: WITHIN GROUP with OVER"),
            Map.entry("SELECT var_pop(d) FROM t", "No function matches var_pop(DATE)"),
            Map.entry("SELECT variance('1') FROM t", "No function matches variance(VARCHAR)"),
            Map.entry("SELECT stddev_pop(x) FROM (VALUES (1e200), (2e200)) v(x)", "STDDEV_POP is out of range!"),
            Map.entry("SELECT var_samp(x) FROM (VALUES (1.0), ('NaN'::DOUBLE)) v(x)", "VARSAMP is out of range!"),
            Map.entry("SELECT 0.5::DOUBLE < true", "Cannot compare values of type DOUBLE and type BOOLEAN"),
            Map.entry("SELECT a FROM t ORDER BY 'x'", "ORDER BY non-integer literal has no effect"),
            Map.entry("SELECT a FROM t ORDER BY 1.5", "ORDER BY non-integer literal has no effect"),
            Map.entry("SELECT a FROM t ORDER BY NULL", "ORDER BY non-integer literal has no effect"),
            Map.entry("SELECT a FROM t ORDER BY -1.5", "ORDER BY non-integer literal has no effect"),
            Map.entry("SELECT list(a ORDER BY -1.5) FROM t", "ORDER BY non-integer literal has no effect"),
            Map.entry("SELECT first(a ORDER BY -(-(-1.5))) FROM t", "ORDER BY non-integer literal has no effect"),
            Map.entry("SELECT greatest(true, 1.5)", "Cannot mix values of type BOOLEAN and DECIMAL(2,1) in greatest"),
            Map.entry("SELECT log(1, 7)", "divison by zero in based logarithm"),
            Map.entry("SELECT e % CAST(-1 AS TINYINT) FROM (SELECT CAST(-128 AS TINYINT) AS e)",
                    "Overflow in division of -128 / -1"),
            Map.entry("SELECT * EXCLUDE (a) FROM (SELECT 1 AS a)", "SELECT list is empty after resolving * expressions!"),
            Map.entry("SELECT a FROM t ORDER BY -1", "ORDER term out of range - should be between 1 and 1"),
            Map.entry("SELECT 1 AS x FROM t GROUP BY -1", "GROUP BY term out of range - should be between 1 and 1"),
            // DuckDB folds the minus signs into the position.
            Map.entry("SELECT a FROM t ORDER BY -(-(-1))", "ORDER term out of range - should be between 1 and 1"),
            Map.entry("SELECT 1 AS x FROM t GROUP BY -(-2)", "GROUP BY term out of range - should be between 1 and 1"),
            Map.entry("SELECT coalesce('2024-01-01', '2024-01-02', d) FROM t",
                    "Cannot mix values of type VARCHAR and DATE in COALESCE operator"),
            Map.entry("SELECT '2024-01-02' BETWEEN '2024-01-01' AND d FROM t",
                    "Cannot mix values of type VARCHAR and DATE in BETWEEN clause"),
            Map.entry("SELECT CASE WHEN a > 0 THEN true WHEN a > 1 THEN a ELSE m END FROM t, w",
                    "Cannot mix values of type DECIMAL(5,2) and BOOLEAN in CASE expression"),
            Map.entry("SELECT string_agg(b ORDER BY 'x') FROM t", "ORDER BY non-integer literal has no effect"),
            Map.entry("SELECT * FROM (VALUES ('2024-01-02'), (DATE '2024-01-01')) v(a)",
                    "Cannot combine types VARCHAR and DATE"),
            Map.entry("SELECT * FROM (VALUES ('2'), (1)) v(a)", "Cannot combine types VARCHAR and INTEGER_LITERAL"),
            Map.entry("SELECT iff(true, 1, 2)", "Function with name iff does not exist"),
            Map.entry("SELECT round(m, s) FROM w", "ROUND(DECIMAL, INTEGER) with non-constant precision is not supported"),
            Map.entry("SELECT coalesce(1.5::DOUBLE, true)",
                    "Cannot mix values of type DOUBLE and BOOLEAN in COALESCE operator"),
            Map.entry("SELECT strftime(d, b) FROM t", "strftime format must be a constant"),
            Map.entry("SELECT strftime(d, '%Q') FROM t", "Failed to parse format specifier %Q"),
            Map.entry("SELECT upper(1)", "No function matches upper(INTEGER)"),
            Map.entry("SELECT nosuch(1)", "Function with name nosuch does not exist"),
            Map.entry("SELECT b > 1 FROM t", "Cannot compare values of type VARCHAR and type INTEGER"),
            Map.entry("SELECT b > a FROM t", "Cannot compare values of type VARCHAR and type INTEGER"),
            Map.entry("SELECT a + b FROM t", "No operator + for INTEGER and VARCHAR"),
            Map.entry("SELECT a + '1' FROM t", "No operator + for INTEGER and VARCHAR"),
            Map.entry("SELECT a LIKE 'x' FROM t", "LIKE needs VARCHAR operands, not INTEGER and VARCHAR"),
            Map.entry("SELECT coalesce(b, 1) FROM t", "Cannot mix values of type VARCHAR and INTEGER"),
            Map.entry("SELECT b BETWEEN 1 AND 2 FROM t", "Cannot mix values of type VARCHAR and INTEGER"),
            Map.entry("SELECT a = 'x' FROM t", "Could not convert string 'x' to an integer"),
            Map.entry("SELECT CAST(d AS INTEGER) FROM t", "Cannot cast DATE to INTEGER"),
            Map.entry("SELECT a FROM nosuch", "Table with name nosuch does not exist"),
            Map.entry("SELECT sum(b) FROM t", "No function matches sum(VARCHAR)"),
            Map.entry("SELECT year(b) FROM t", "No function matches year(VARCHAR)"),
            Map.entry("VALUES ('a'), (1)", "Cannot combine types VARCHAR and INTEGER_LITERAL"),
            Map.entry("VALUES (1), ('a')", "Could not convert string 'a' to INTEGER"),
            Map.entry("SELECT a FROM t UNION ALL SELECT d FROM t", "Cannot combine types INTEGER and DATE"),
            Map.entry("SELECT s.nope FROM n", "Could not find key \"nope\" in struct"),
            Map.entry("SELECT id.a FROM n", "Cannot extract field 'a' from expression \"id\""),
            Map.entry("SELECT l.a FROM n", "Cannot extract field 'a' from expression \"l\""),
            Map.entry("SELECT s.a.b FROM n", "Cannot extract field 'b' from expression \"struct_extract(s, 'a')\""),
            Map.entry("SELECT nope.a FROM n", "Referenced table \"nope\" not found!"),
            Map.entry("SELECT s[1] FROM n", "struct_extract with an integer key can only be used on unnamed structs"),
            Map.entry("SELECT s[b] FROM (SELECT {'a': 1} AS s, 'a' AS b)",
                    "Key name for struct_extract needs to be a constant string"),
            Map.entry("SELECT [true, 1.5]", "Cannot mix values of type BOOLEAN and DECIMAL(2,1) in list_value"),
            Map.entry("SELECT [1, 'a']", "Could not convert string 'a' to an integer"),
            Map.entry("SELECT ['x', 'y', 1.5]", "Could not convert string 'x' to a DECIMAL"),
            Map.entry("SELECT MAP {'a': 1, 2: 3}", "Could not convert string 'a' to an integer"),
            Map.entry("SELECT {'a': 1, 'A': 2}", "Duplicate struct entry name \"A\""),
            Map.entry("SELECT struct_pack(1)", "Need named argument for struct pack, e.g. STRUCT_PACK(a := b)"),
            Map.entry("SELECT MAP {'a': 1, 'a': 2}", "Map keys must be unique."),
            Map.entry("SELECT MAP {NULL: 1}", "Map keys can not be NULL."),
            Map.entry("SELECT map(['a'], [1, 2])", "The map key list does not align with the map value list."),
            Map.entry("SELECT list_sort([1], 'UP')", "Unrecognized sort order \"UP\""),
            Map.entry("SELECT list_sort(l, b) FROM (SELECT [1] AS l, 'ASC' AS b)", "Sorting order must be a constant"),
            Map.entry("SELECT regexp_matches(b, 'a', b) FROM t",
                    "The options of a regular expression must be a constant"),
            Map.entry("SELECT regexp_extract(b, '(a)', a) FROM t",
                    "The group of a regular expression must be a constant"),
            Map.entry("SELECT regexp_matches(b, 'a', 'x') FROM t", "Unrecognized Regex option x"),
            Map.entry("SELECT CAST({'a': 1} AS STRUCT(b INTEGER))",
                    "Cannot cast STRUCT(a INTEGER) to STRUCT(b INTEGER)"),
            Map.entry("SELECT CAST(x AS STRUCT(a INTEGER, A VARCHAR)) FROM (SELECT 1 AS x)",
                    "Duplicate STRUCT type argument name \"A\""),
            Map.entry("SELECT list_contains(['a'], 1)", "No function matches list_contains(VARCHAR[], INTEGER)"),
            Map.entry("SELECT CASE WHEN true THEN [1] ELSE ['a'] END",
                    "Cannot mix values of type VARCHAR[] and INTEGER[] in CASE expression"),
            Map.entry("SELECT l[1.5] FROM n", "No function matches list_extract(INTEGER[], DECIMAL(2,1))"),
            Map.entry("SELECT array_length(l, 2) FROM n",
                    "array_length for lists with dimensions other than 1 not implemented"),
            Map.entry("SELECT len(s) FROM n", "No function matches len(STRUCT("),
            Map.entry("SELECT unnest(unnest(ll)) FROM n", "Nested UNNEST calls are not supported"),
            Map.entry("SELECT unnest(1)", "UNNEST() can only be applied to lists, structs and NULL, not INTEGER"),
            Map.entry("SELECT unnest(m) FROM n",
                    "UNNEST() can only be applied to lists, structs and NULL, not MAP(VARCHAR, INTEGER)"),
            Map.entry("SELECT unnest(s) + 1 FROM n", "UNNEST() on a struct column can only be applied as the root"),
            Map.entry("SELECT id FROM n WHERE unnest(l) > 1", "UNNEST not supported here"),
            Map.entry("SELECT count(*) FROM n GROUP BY unnest(l)", "UNNEST not supported here"),
            Map.entry("SELECT sum(unnest(l)) FROM n", "UNNEST not supported here"),
            Map.entry("SELECT id FROM n GROUP BY id HAVING unnest([1]) = 1", "UNNEST not supported here"),
            Map.entry("SELECT 1 FROM n JOIN n m ON unnest(n.l) = 1", "UNNEST not supported here"),
            Map.entry("SELECT * FROM (VALUES (unnest([1, 2])))", "UNNEST not supported here"),
            Map.entry("SELECT id, unnest(l) FROM n GROUP BY id", "column \"l\" must appear in the GROUP BY clause"),
            Map.entry("SELECT * FROM unnest(NULL)", "UNNEST requires a single list as input"),
            Map.entry("SELECT * FROM unnest(1)", "UNNEST requires a single list as input"),
            Map.entry("SELECT * FROM n, unnest(n.s)", "UNNEST requires a single list as input"),
            Map.entry("SELECT * FROM unnest(n.l) AS u(x), n", "Referenced table \"n\" not found!"),
            Map.entry("SELECT * FROM n RIGHT JOIN unnest(n.l) AS u(x) ON true",
                    "The combining JOIN type must be INNER or LEFT for a LATERAL reference"),
            Map.entry("SELECT a FROM t WHERE a = (SELECT a FROM u)", "More than one row returned by a subquery"),
            Map.entry("SELECT (SELECT a, f FROM u)", "Subquery returns 2 columns - expected 1"),
            Map.entry("SELECT a FROM t WHERE a IN (SELECT a, f FROM u)", "Subquery returns 2 columns - expected 1"),
            Map.entry("SELECT a FROM t WHERE b IN (SELECT a FROM u)",
                    "Cannot compare values of type VARCHAR and INTEGER in IN/ANY/ALL clause"),
            Map.entry("SELECT a FROM t WHERE 1 NOT IN (SELECT f FROM u)",
                    "Cannot compare values of type INTEGER_LITERAL and VARCHAR in IN/ANY/ALL clause"),
            Map.entry("SELECT a FROM t WHERE (a > 1) IN (SELECT c FROM t)",
                    "Cannot compare values of type BOOLEAN and DOUBLE in IN/ANY/ALL clause"),
            Map.entry("SELECT (-170141183460469231731687303715884105728)::HUGEINT % (s - 8) FROM w",
                    "Overflow in division of -170141183460469231731687303715884105728 / -1"),
            Map.entry("SELECT a, (SELECT f FROM u WHERE u.a = t.a) FROM t", "More than one row returned by a subquery"),
            Map.entry("SELECT a FROM t WHERE row_number() OVER () > 1",
                    "WHERE clause cannot contain window functions!"),
            Map.entry("SELECT t.a FROM t JOIN u ON row_number() OVER () = 1",
                    "WHERE clause cannot contain window functions!"),
            Map.entry("SELECT a FROM t GROUP BY row_number() OVER ()",
                    "GROUP BY clause cannot contain window functions!"),
            Map.entry("SELECT sum(row_number() OVER ()) FROM t",
                    "aggregate function calls cannot contain window function calls"),
            Map.entry("SELECT sum(a) OVER (ROWS BETWEEN CURRENT ROW AND 1 PRECEDING) FROM t",
                    "frame starting from current row cannot have preceding rows"),
            Map.entry("SELECT sum(a) OVER (ROWS 1 FOLLOWING) FROM t",
                    "frame starting from following row cannot end with current row"),
            Map.entry("SELECT sum(a) OVER (ROWS BETWEEN UNBOUNDED FOLLOWING AND CURRENT ROW) FROM t",
                    "frame start cannot be UNBOUNDED FOLLOWING"),
            Map.entry("SELECT a FROM t WINDOW w AS (ORDER BY a), w AS (ORDER BY b)",
                    "window \"w\" is already defined"),
            Map.entry("SELECT a FROM t GROUP BY a HAVING row_number() OVER () > 1",
                    "HAVING clause cannot contain window functions!"),
            Map.entry("SELECT row_number() OVER (ORDER BY row_number() OVER ()) FROM t",
                    "window functions are not allowed in window definitions"),
            Map.entry("SELECT lag(row_number() OVER ()) OVER () FROM t", "window function calls cannot be nested"),
            Map.entry("SELECT a FROM t QUALIFY a > 1",
                    "at least one window function must appear in the SELECT column or QUALIFY clause"),
            Map.entry("SELECT k, sum(a) OVER () FROM t GROUP BY ALL", "Cannot group on a window clause"),
            Map.entry("SELECT k, sum(a) OVER () FROM t GROUP BY k", "column \"a\" must appear in the GROUP BY clause"),
            Map.entry("SELECT ntile() OVER () FROM t", "NTILE needs 1 parameter, got 0"),
            Map.entry("SELECT upper(b) OVER () FROM t", "upper is not an aggregate function"),
            Map.entry("SELECT foo(a) OVER () FROM t", "Aggregate Function with name foo does not exist!"),
            Map.entry("SELECT row_number() FILTER (WHERE a > 1) OVER () FROM t",
                    "FILTER is not implemented for non-aggregate window functions!"),
            Map.entry("SELECT lag(DISTINCT a) OVER () FROM t",
                    "DISTINCT is not implemented for non-aggregate window functions!"),
            Map.entry("SELECT sum(a IGNORE NULLS) OVER () FROM t",
                    "RESPECT/IGNORE NULLS is not supported for windowed aggregates"),
            Map.entry("SELECT a, row_number() OVER w FROM t WINDOW v AS (ORDER BY a)", "window \"w\" does not exist"),
            Map.entry("SELECT sum(a) OVER (ORDER BY a, k RANGE BETWEEN 1 PRECEDING AND CURRENT ROW) FROM t",
                    "RANGE frames must have only one ORDER BY expression"),
            Map.entry("SELECT sum(a) OVER (ORDER BY b RANGE BETWEEN 1 PRECEDING AND CURRENT ROW) FROM t",
                    "Cannot use an offset of type INTEGER in a RANGE frame over an order key of type VARCHAR"),
            Map.entry("SELECT sum(a) OVER (ORDER BY a RANGE BETWEEN INTERVAL 1 DAY PRECEDING AND CURRENT ROW) FROM t",
                    "Cannot use an INTERVAL as the offset of a RANGE frame over an order key of type INTEGER"),
            Map.entry("SELECT sum(a) OVER (ORDER BY e RANGE BETWEEN CURRENT ROW AND 124 FOLLOWING) FROM t",
                    "Overflow in addition of TINYINT (4 + 124)"),
            Map.entry("SELECT sum(a) OVER (ORDER BY a RANGE BETWEEN -1 PRECEDING AND CURRENT ROW) FROM t",
                    "Invalid RANGE PRECEDING value"),
            Map.entry("SELECT first(c) FILTER (WHERE a > 1) OVER (ORDER BY a) FROM t",
                    "FILTER is not implemented for non-aggregate window functions!"),
            Map.entry("SELECT ntile(0) OVER () FROM t", "Argument for ntile must be greater than zero"),
            Map.entry("SELECT sum(a) FILTER (WHERE sum(a) > 1) FROM t", "aggregate function calls cannot be nested"),
            Map.entry("SELECT * FROM range(1, 5, 0)", "interval cannot be 0!"),
            Map.entry("SELECT b, grouping(k) FROM t GROUP BY ROLLUP (b)",
                    "GROUPING child \"k\" must be a grouping column"),
            Map.entry("SELECT b, a FROM t GROUP BY ROLLUP (b)", "column \"a\" must appear in the GROUP BY clause"),
            Map.entry("SELECT b, count(*) FROM t GROUP BY ALL, ROLLUP (b)",
                    "Not supported: GROUP BY ALL with other items"),
            Map.entry("SELECT regexp_extract(NULL, NULL, -1)", "Group index must be between 0 and 9!"),
            Map.entry("SELECT regexp_extract(b, 'x', 10) FROM t", "Group index must be between 0 and 9!"),
            Map.entry("SELECT a FROM t WHERE a = ANY (SELECT a, f FROM u)", "Subquery returns 2 columns - expected 1"),
            Map.entry("SELECT a FROM t WHERE c > ANY (SELECT f FROM u)",
                    "Cannot compare values of type DOUBLE and VARCHAR in IN/ANY/ALL clause"),
            Map.entry("SELECT a FROM t WHERE (a, b) IN (SELECT a FROM u)", "Subquery returns 1 columns - expected 2"),
            Map.entry("SELECT a FROM t WHERE (a, b, c) IN ((1, 'x'))", "Cannot cast STRUCTs of different size"),
            Map.entry("SELECT a FROM t WHERE (a, b) IN (SELECT u.a, u.f FROM u WHERE u.a = t.a)",
                    "Correlated IN/ANY/ALL with multiple columns not yet supported"),
            Map.entry("SELECT * FROM generate_series(TIMESTAMP '2024-01-01', TIMESTAMP '2024-01-03', INTERVAL 0 DAY)",
                    "interval cannot be 0!"),
            Map.entry("SELECT range(TIMESTAMP '2024-01-01', TIMESTAMP '2024-03-03', INTERVAL '1 month -1 day')",
                    "Interval with mix of negative/positive entries not supported"),
            Map.entry("SELECT abs(a) FILTER (WHERE a > 1) FROM t",
                    "Function \"abs\" is a Scalar Function. \"DISTINCT\", \"FILTER\", and \"ORDER BY\" are only"),
            Map.entry("SELECT lag(a, 1, 'x') OVER (ORDER BY a) FROM t", "Could not convert string 'x'"));

    /** Texts DuckDB runs and FyrQL rejects on purpose, with the start of FyrQL's message. */
    static final List<Map.Entry<String, String>> DEVIATIONS = List.of(
            Map.entry("SELECT j->'$.b[*]' FROM js", "Not supported: the wildcard in the JSON path '$.b[*]'"),
            Map.entry("SELECT j->'$..a' FROM js", "Not supported: the wildcard in the JSON path '$..a'"),
            Map.entry("SELECT DISTINCT a FROM t ORDER BY b",
                    "For SELECT DISTINCT, ORDER BY expressions must appear in select list"),
            Map.entry("SELECT sqrt('4')", "No function matches sqrt(VARCHAR)"),
            Map.entry("SELECT avg(d) FROM t", "No function matches avg(DATE)"),
            Map.entry("SELECT * FROM u x NATURAL JOIN LATERAL (SELECT x.a AS a) y",
                    "Not supported: NATURAL or USING with a LATERAL reference"),
            // JSqlParser does not read a filter after WITHIN GROUP; the filter goes into the call instead.
            Map.entry("SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY c) FILTER (WHERE a > 1) FROM t",
                    "Syntax error"),
            // A string does not convert to a nested type, a slice is no index, and a list has no fixed size.
            Map.entry("SELECT [1, 2] = '[1, 2]'", "Cannot cast VARCHAR to INTEGER[]"),
            Map.entry("SELECT '[1, 2]'::INTEGER[]", "Cannot cast VARCHAR to INTEGER[]"),
            Map.entry("SELECT ([1, 2, 3])[2:3]", "Not supported: slices"),
            Map.entry("SELECT CAST(x AS INTEGER[2]) FROM (SELECT [1, 2] AS x)",
                    "Arrays of a fixed size are not supported"),
            Map.entry("SELECT row(1, 'a')", "Function with name row does not exist"),
            Map.entry("SELECT CAST(MAP {'a': 1} AS MAP(VARCHAR, BIGINT))", "Syntax error"),
            // DuckDB unnests lists side by side, keeps the rows without elements in a LEFT JOIN, and unnests a
            // struct that an aggregate gives.
            Map.entry("SELECT unnest(l), unnest(ll) FROM n",
                    "Not supported: UNNEST of more than one list in a select list"),
            Map.entry("SELECT unnest(any_value(s)) FROM n",
                    "UNNEST() on a struct column can only be applied as the root element"),
            Map.entry("SELECT unnest(l, recursive := true) FROM n", "Not supported: named arguments"),
            // Subqueries go in WHERE, HAVING, the select list and the order of a query without aggregates.
            Map.entry("SELECT count(*) FROM t ORDER BY (SELECT max(a) FROM u)", "Not supported: a subquery here"),
            Map.entry("SELECT t.a FROM t JOIN u ON t.a = u.a AND u.a IN (SELECT 1)", "Not supported: a subquery here"),
            Map.entry("SELECT a IN (SELECT 1), count(*) FROM t GROUP BY 1", "Not supported: a subquery here"),
            Map.entry("SELECT sum((SELECT 1)) FROM t", "Not supported: a subquery here"),
            // DuckDB also takes grouping sets in a correlated subquery, and items before GROUPING SETS, which
            // JSqlParser does not read.
            Map.entry("SELECT a FROM t WHERE EXISTS (SELECT f FROM u WHERE u.a = t.a GROUP BY ROLLUP (f))",
                    "Not supported: grouping sets or GROUPING in a correlated subquery"),
            Map.entry("SELECT b, k, count(*) FROM t GROUP BY b, GROUPING SETS ((k), ())", "Syntax error"),
            // DuckDB also takes DISTINCT ON in a correlated subquery, and a row with = ANY.
            Map.entry("SELECT a, (SELECT DISTINCT ON (a) n FROM u WHERE u.a = t.a ORDER BY a, n) FROM t",
                    "Not supported: DISTINCT ON in a correlated subquery"),
            Map.entry("SELECT a FROM t WHERE (a, b) = ANY (SELECT a, f FROM u)", "Not supported: row values"),
            Map.entry("SELECT (SELECT t.b FROM u LIMIT 1) FROM t",
                    "Not supported: a reference to the outer query outside the WHERE clause of a subquery"),
            Map.entry("SELECT a FROM t WHERE EXISTS (SELECT 1 FROM u WHERE EXISTS (SELECT 1 FROM u x WHERE x.a = t.a))",
                    "Not supported: a reference to a query more than one level out of a subquery"),
            Map.entry("SELECT a, (SELECT count(*) FROM u WHERE u.a < t.a) FROM t",
                    "Not supported: a correlated condition of an aggregating subquery that is not an equality"),
            Map.entry("SELECT a, (SELECT count(*) FROM u WHERE u.a = t.a HAVING count(*) > 1) FROM t",
                    "Not supported: HAVING in a correlated subquery without GROUP BY"),
            Map.entry("SELECT a, (SELECT f FROM u WHERE u.a = t.a ORDER BY f LIMIT 1) FROM t",
                    "Not supported: LIMIT or OFFSET in a correlated subquery"),
            Map.entry("SELECT a FROM t WHERE EXISTS (SELECT max(n) FROM u WHERE u.a = t.a)",
                    "Not supported: EXISTS or IN with a correlated subquery that aggregates without GROUP BY"),
            Map.entry("SELECT a, (SELECT DISTINCT f FROM u WHERE u.a = t.a AND f <> 's') FROM t",
                    "Not supported: DISTINCT in a correlated scalar subquery"),
            Map.entry("SELECT a FROM t WHERE EXISTS (SELECT 1 FROM u WHERE u.a = t.a OR u.n > (SELECT 1))",
                    "Not supported: a subquery in a condition that references the outer query"),
            Map.entry("SELECT a FROM t WHERE EXISTS (SELECT 1 FROM u WHERE t.a IN (SELECT a FROM u))",
                    "Not supported: IN with a subquery whose value references the outer query"),
            // JSqlParser reads a window that names another and adds to it as a syntax error, and a filter without
            // WHERE.
            Map.entry("SELECT count(a) FILTER (a > 1) FROM t", "Syntax error"),
            // DuckDB also makes series of timestamps with a time zone, keeps the rows without elements in a LEFT
            // JOIN with a lateral series, and lets a series in the FROM of a subquery read the outer query, as it
            // does for unnest.
            Map.entry("SELECT * FROM range(TIMESTAMPTZ '2024-01-01', TIMESTAMPTZ '2024-01-04', INTERVAL 1 DAY)",
                    "No function matches range(TIMESTAMP WITH TIME ZONE"),
            Map.entry("SELECT (SELECT sum(range) FROM range(t.a)) FROM t", "Referenced table \"t\" not found!"),
            Map.entry("SELECT sum(a) OVER (w ORDER BY a) FROM t WINDOW w AS (PARTITION BY b)", "Syntax error"),
            // JSqlParser reads a partition in parentheses as the list of all; ((a % 2)), k it reads.
            Map.entry("SELECT count(*) OVER (PARTITION BY (a % 2), k) FROM t", "Syntax error"),
            // DuckDB also takes an order in the arguments of a window function, frame offsets that are no
            // constants or NULL, and window functions in a correlated subquery, whose join sits above them.
            Map.entry("SELECT lag(a ORDER BY a) OVER () FROM t", "Not supported: ORDER BY in the arguments of lag"),
            Map.entry("SELECT sum(a) OVER (ORDER BY a ROWS BETWEEN a PRECEDING AND CURRENT ROW) FROM t",
                    "Not supported: a frame offset that is not a constant"),
            Map.entry("SELECT sum(a) OVER (ORDER BY a ROWS BETWEEN NULL PRECEDING AND CURRENT ROW) FROM t",
                    "Not supported: NULL as the offset of a frame"),
            Map.entry("SELECT a FROM t WHERE EXISTS (SELECT rank() OVER (ORDER BY f) FROM u WHERE u.a = t.a)",
                    "Not supported: a window function in a correlated subquery"),
            Map.entry("SELECT a, row_number() OVER (ORDER BY (SELECT 1)) FROM t", "Not supported: a subquery here"));

    private static FyrQL engine;
    private static DuckDbReference duck;
    private static Binder binder;

    @BeforeAll
    static void setUp() {
        engine = FyrQL.builder().register(CorpusTables.builder().build()).build();
        duck = new DuckDbReference();
        CorpusTables.load(engine, duck);
        binder = new Binder(engine.catalog(), FunctionRegistry.standard());
    }

    @AfterAll
    static void tearDown() {
        duck.close();
        engine.close();
    }

    private static PlanNode plan(String sql) {
        return binder.bind(SqlParser.parse(sql));
    }

    @Test
    void corpusAgreesWithDuckDb() {
        List<String> failures = new ArrayList<>();
        List<String> queries = new ArrayList<>(QUERIES);
        queries.addAll(ParserMeaningTest.QUERIES);
        for (String sql : queries) {
            try {
                PlanNode plan = plan(sql);
                Schema schema = plan.schema();
                Columns columns = duckColumns(sql);
                List<String> types = schema.types().stream().map(DataType::sqlName).toList();
                if (!columns.types().equals(types)) {
                    failures.add(sql + "\n  types: DuckDB " + columns.types() + ", FyrQL " + types);
                    continue;
                }
                List<String> names = schema.fields().stream().map(Schema.Field::name).toList();
                // The texts of the parser test fold constants in their names, as in -(-3), which FyrQL keeps.
                for (int i = 0; i < names.size() && QUERIES.contains(sql); i++) {
                    // DuckDB names other expressions by its own rendering of them, which FyrQL does not copy.
                    String name = columns.names().get(i);
                    if (name.indexOf('(') < 0 && name.indexOf('\'') < 0 && name.indexOf('"') < 0
                            && !name.equals(names.get(i))) {
                        failures.add(sql + "\n  names: DuckDB " + columns.names() + ", FyrQL " + names);
                        break;
                    }
                }
                ResultComparison.Outcome outcome = ResultComparison.compare(schema, duck.query(sql, schema),
                        engine.rows(plan), Plans.ordered(plan));
                if (!outcome.same()) {
                    failures.add(sql + "\n" + outcome.report() + "\n" + Plans.print(plan));
                }
            } catch (RuntimeException | SQLException e) {
                failures.add(sql + "\n  " + e);
            }
        }
        if (!failures.isEmpty()) {
            fail(failures.size() + " of " + queries.size() + " queries differ:\n\n" + String.join("\n\n", failures));
        }
    }

    /**
     * Runs the texts over the table {@code n} again, with {@code n} a
     * Parquet file that DuckDB writes, in a Parquet source named
     * {@code memory} next to the other tables in a memory source.
     */
    @Test
    void textsOverNestedColumnsAgreeWithDuckDbWhenTheyAreReadFromParquet(@TempDir Path dir) {
        Path file = dir.resolve("n.parquet");
        duck.execute("COPY n TO '" + file.toAbsolutePath().toString().replace('\\', '/') + "' (FORMAT parquet)");
        Pattern overN = Pattern.compile("\\b(FROM|JOIN) n\\b");
        List<String> queries = new ArrayList<>(QUERIES);
        queries.addAll(ParserMeaningTest.QUERIES);
        queries.removeIf(sql -> !overN.matcher(sql).find());
        assertTrue(queries.size() > 50, queries::toString);
        List<String> failures = new ArrayList<>();
        try (FyrQL parquet = FyrQL.builder()
                .register(ParquetConnector.builder(CorpusTables.SOURCE).path("n", file).batchSize(2).build())
                .register(CorpusTables.builder("other", false).build()).build()) {
            TableRef n = TableRef.of(CorpusTables.SOURCE, "n");
            assertEquals(engine.scan(n).schema().types(), parquet.scan(n).schema().types());
            for (String sql : queries) {
                try {
                    PlanNode plan = parquet.plan(sql);
                    Schema schema = plan.schema();
                    ResultComparison.Outcome outcome = ResultComparison.compare(schema, duck.query(sql, schema),
                            parquet.rows(plan), Plans.ordered(plan));
                    if (!outcome.same()) {
                        failures.add(sql + "\n" + outcome.report() + "\n" + parquet.explain(plan));
                    }
                } catch (RuntimeException e) {
                    failures.add(sql + "\n  " + e);
                }
            }
        }
        if (!failures.isEmpty()) {
            fail(failures.size() + " of " + queries.size() + " queries differ:\n\n" + String.join("\n\n", failures));
        }
    }

    @Test
    void errorsAgreeWithDuckDb() {
        List<String> failures = new ArrayList<>();
        for (Map.Entry<String, String> error : ERRORS) {
            String sql = error.getKey();
            String message = fyrqlError(sql);
            if (message == null || !message.startsWith(error.getValue())) {
                failures.add(sql + "\n  FyrQL: " + message + "\n  expected: " + error.getValue());
            }
            if (duckError(sql) == null) {
                failures.add(sql + "\n  DuckDB runs it");
            }
        }
        for (Map.Entry<String, String> deviation : DEVIATIONS) {
            String sql = deviation.getKey();
            String message = fyrqlError(sql);
            if (message == null || !message.startsWith(deviation.getValue())) {
                failures.add(sql + "\n  FyrQL: " + message + "\n  expected: " + deviation.getValue());
            }
            String duckError = duckError(sql);
            if (duckError != null) {
                failures.add(sql + "\n  DuckDB rejects it too: " + duckError);
            }
        }
        assertTrue(failures.isEmpty(), String.join("\n\n", failures));
    }

    /** Returns FyrQL's message for a text that does not bind or run, or {@code null} if it runs. */
    private static String fyrqlError(String sql) {
        try {
            engine.rows(plan(sql));
            return null;
        } catch (SqlException e) {
            return e.reason();
        } catch (RuntimeException e) {
            return e.getMessage();
        }
    }

    /** Returns DuckDB's message for a text it rejects, or {@code null} if it runs it. */
    private static String duckError(String sql) {
        try (Statement s = duck.connection().createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                // Read every row, so that errors during the execution surface.
            }
            return null;
        } catch (SQLException e) {
            return e.getMessage();
        }
    }

    /** The names and types of the columns of a result. */
    private record Columns(List<String> names, List<String> types) {
    }

    /** The columns DuckDB gives the result of a query. */
    private static Columns duckColumns(String sql) throws SQLException {
        try (Statement s = duck.connection().createStatement(); ResultSet rs = s.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            List<String> names = new ArrayList<>();
            List<String> types = new ArrayList<>();
            for (int i = 1; i <= md.getColumnCount(); i++) {
                names.add(md.getColumnLabel(i));
                types.add(md.getColumnTypeName(i));
            }
            return new Columns(names, types);
        }
    }
}
