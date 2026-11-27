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

package net.fyrql.optimizer;

import net.fyrql.connector.memory.MemoryConnector;
import net.fyrql.core.expr.Expressions;
import net.fyrql.core.plan.PlanNode;
import net.fyrql.core.plan.PlanNode.AggregateCall;
import net.fyrql.core.plan.PlanNode.AggregateFunction;
import net.fyrql.core.plan.PlanNode.Scan;
import net.fyrql.core.plan.Plans;
import net.fyrql.core.plan.TableRef;
import net.fyrql.core.type.DataType;
import net.fyrql.core.type.Schema;
import net.fyrql.exec.Executor;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

class DistinctAggregationTest {

    /** {@code g, x DOUBLE, y BIGINT, s VARCHAR, f BOOLEAN, d DECIMAL(10,2)}: equal doubles that differ, NULLs. */
    private static final Schema D = Schema.of(new Schema.Field("g", DataType.INTEGER),
            new Schema.Field("x", DataType.DOUBLE), new Schema.Field("y", DataType.BIGINT),
            new Schema.Field("s", DataType.VARCHAR), new Schema.Field("f", DataType.BOOLEAN),
            new Schema.Field("d", DataType.decimal(10, 2)));
    private static final TableRef D_REF = TableRef.of(Tables.SOURCE, "d");
    private static final TableRef EMPTY_REF = TableRef.of(Tables.SOURCE, "empty");
    private static final MemoryConnector MEMORY = MemoryConnector.builder(Tables.SOURCE).batchSize(3)
            .table("d", D, List.of(
                    row(1, 0.0, 10L, "a", true, "1.50"), row(1, -0.0, 20L, "b", false, "2.25"),
                    row(1, Double.NaN, null, "a", true, null), row(1, Double.NaN, 5L, null, true, "0.10"),
                    row(2, null, 7L, "c", false, "3.00"), row(2, null, null, "c", true, "3.00"),
                    row(null, 1.5, 3L, "a", true, "-1.00"), row(3, 2.0, 1L, "b", true, "4.00"),
                    row(3, 2.0, 1L, "b", false, "4.00"), row(1, 0.0, 10L, "a", null, "1.50")))
            .table("empty", D, List.of())
            .build();
    private static final Executor EXECUTOR = Tables.executor(MEMORY);

    private static final int G = 0;
    private static final int X = 1;
    private static final int Y = 2;
    private static final int S = 3;
    private static final int F = 4;
    private static final int DEC = 5;

    private static Object[] row(Integer g, Double x, Long y, String s, Boolean f, String d) {
        return new Object[] {g, x, y, s, f, d == null ? null : new BigDecimal(d)};
    }

    private static AggregateCall call(AggregateFunction function, int column, boolean distinct) {
        return new AggregateCall(function, column, distinct, function.name().toLowerCase() + "_" + column
                + (distinct ? "_d" : ""));
    }

    private static AggregateCall countStar() {
        return new AggregateCall(AggregateFunction.COUNT_STAR, -1, false, "n");
    }

    private static AggregateCall filtered(AggregateCall c, int filter) {
        return new AggregateCall(c.function(), c.column(), c.distinct(), c.name() + "_f", c.separator(), c.orderBy(),
                filter);
    }

    private static PlanNode.Aggregate aggregate(List<Integer> groups, AggregateCall... calls) {
        return aggregate(D_REF, groups, calls);
    }

    private static PlanNode.Aggregate aggregate(TableRef table, List<Integer> groups, AggregateCall... calls) {
        return new PlanNode.Aggregate(Scan.all(table, D), groups, List.of(calls));
    }

    /** The rows in their order, as text, so that {@code -0.0} differs from {@code 0.0}. */
    private static List<String> rows(PlanNode plan) {
        List<String> result = new ArrayList<>();
        for (Object[] r : Tables.rows(EXECUTOR, plan)) {
            result.add(Arrays.toString(r));
        }
        return result;
    }

    /** Splits the aggregation, which must run in two steps, and checks that nothing else changes. */
    private static PlanNode split(PlanNode.Aggregate plan) {
        PlanNode split = DistinctAggregation.split(plan);
        // A projection only for the counts.
        boolean counts = plan.aggregates().stream().anyMatch(c -> !c.distinct()
                && (c.function() == AggregateFunction.COUNT_STAR || c.function() == AggregateFunction.COUNT));
        PlanNode top = counts ? assertInstanceOf(PlanNode.Project.class, split).input() : split;
        PlanNode.Aggregate second = assertInstanceOf(PlanNode.Aggregate.class, top);
        PlanNode.Aggregate first = assertInstanceOf(PlanNode.Aggregate.class, second.input());
        assertSame(plan.input(), first.input());
        for (AggregateCall c : first.aggregates()) {
            assertFalse(c.distinct(), c::name);
        }
        for (AggregateCall c : second.aggregates()) {
            assertFalse(c.distinct(), c::name);
        }
        same(plan, split);
        return split;
    }

    private static void same(PlanNode plan, PlanNode split) {
        for (int c = 0; c < plan.schema().size(); c++) {
            assertEquals(plan.schema().name(c), split.schema().name(c));
        }
        assertEquals(plan.schema().types(), split.schema().types());
        assertEquals(rows(plan), rows(split));
        assertEquals(split, DistinctAggregation.split(split), "a split plan stays as it is");
    }

    @Test
    void anAggregationWithoutKeysRunsInTwoSteps() {
        PlanNode split = split(aggregate(List.of(), call(AggregateFunction.COUNT, X, true), countStar(),
                call(AggregateFunction.COUNT, Y, false), call(AggregateFunction.SUM, Y, false),
                call(AggregateFunction.MIN, S, false), call(AggregateFunction.MAX, Y, false),
                call(AggregateFunction.SUM, DEC, false)));
        // 0.0 and -0.0 are one value, as are the NaNs; NULL does not count.
        assertEquals(List.of("[4, 10, 8, 57, a, 20, 18.35]"), rows(split));
    }

    @Test
    void theGroupsKeepTheOrderOfTheirFirstRowsAndTheFirstOfEqualValues() {
        PlanNode.Aggregate plan = aggregate(List.of(G), call(AggregateFunction.COUNT, X, true),
                call(AggregateFunction.SUM, X, true), call(AggregateFunction.AVG, X, true), countStar(),
                filtered(countStar(), F), filtered(call(AggregateFunction.SUM, Y, false), F));
        split(plan);
        // 0.0 and -0.0 are one value, the NaNs another; a group whose x are all NULL counts 0.
        assertEquals("[1, 2, NaN, NaN, 5, 3, 15]", rows(plan).get(0));
        assertEquals("[2, 0, null, null, 2, 1, null]", rows(plan).get(1));
    }

    @Test
    void exactSumsAndAveragesOfDistinctIntegersAndDecimals() {
        split(aggregate(List.of(G), call(AggregateFunction.SUM, Y, true), call(AggregateFunction.AVG, Y, true),
                call(AggregateFunction.COUNT, Y, true), call(AggregateFunction.SUM, DEC, false),
                call(AggregateFunction.MIN, DEC, false)));
        split(aggregate(List.of(G, S), call(AggregateFunction.SUM, DEC, true), call(AggregateFunction.AVG, DEC, true),
                call(AggregateFunction.MAX, S, false), filtered(call(AggregateFunction.COUNT, Y, false), F)));
    }

    @Test
    void aDistinctColumnThatIsAKeyAndAnEmptyInput() {
        split(aggregate(List.of(X), call(AggregateFunction.COUNT, X, true), countStar()));
        PlanNode empty = split(aggregate(EMPTY_REF, List.of(), call(AggregateFunction.COUNT, X, true), countStar(),
                call(AggregateFunction.COUNT, Y, false), call(AggregateFunction.SUM, Y, false),
                call(AggregateFunction.SUM, X, true)));
        assertEquals(List.of("[0, 0, 0, null, null]"), rows(empty));
        split(aggregate(EMPTY_REF, List.of(G), call(AggregateFunction.COUNT, X, true), countStar()));
    }

    @Test
    void minMaxAndBooleansDropTheirDistinct() {
        PlanNode.Aggregate plan = aggregate(List.of(G), call(AggregateFunction.MIN, X, true),
                call(AggregateFunction.MAX, S, true), call(AggregateFunction.BOOL_AND, F, true),
                call(AggregateFunction.BOOL_OR, F, true));
        PlanNode.Aggregate result = assertInstanceOf(PlanNode.Aggregate.class, DistinctAggregation.split(plan));
        for (AggregateCall c : result.aggregates()) {
            assertFalse(c.distinct(), c::name);
        }
        same(plan, result);
        // With a count of distinct values beside them, they are parts of the two steps; min over doubles is not.
        split(aggregate(List.of(G), call(AggregateFunction.MIN, S, true), call(AggregateFunction.COUNT, Y, true)));
        PlanNode doubles = DistinctAggregation.split(aggregate(List.of(G), call(AggregateFunction.MIN, X, true),
                call(AggregateFunction.COUNT, Y, true)));
        assertInstanceOf(PlanNode.Aggregate.class, doubles);
    }

    @Test
    void otherAggregationsStayAsTheyAre() {
        List<PlanNode.Aggregate> unchanged = List.of(
                aggregate(List.of(), call(AggregateFunction.COUNT, X, true), call(AggregateFunction.COUNT, Y, true)),
                aggregate(List.of(G), call(AggregateFunction.COUNT, X, true), call(AggregateFunction.AVG, Y, false)),
                aggregate(List.of(G), call(AggregateFunction.COUNT, Y, true), call(AggregateFunction.MAX, X, false)),
                aggregate(List.of(G), filtered(call(AggregateFunction.COUNT, X, true), F)),
                aggregate(List.of(G), new AggregateCall(AggregateFunction.STRING_AGG, S, true, "agg")),
                aggregate(List.of(G), call(AggregateFunction.COUNT, Y, true),
                        new AggregateCall(AggregateFunction.LIST, S, false, "l")),
                aggregate(List.of(G), call(AggregateFunction.SUM, Y, false), countStar()));
        for (PlanNode.Aggregate plan : unchanged) {
            assertSame(plan, DistinctAggregation.split(plan), plan::toString);
        }
    }

    @Test
    void theOptimizerSplitsTheAggregationsThatTheEngineRuns() {
        for (PlanNode.Aggregate a : List.of(aggregate(List.of(G), call(AggregateFunction.COUNT, Y, true)),
                aggregate(List.of(G), call(AggregateFunction.COUNT, Y, true), countStar()))) {
            PlanNode plan = new PlanNode.Filter(a, Expressions.gt(Expressions.col(1, DataType.BIGINT),
                    Expressions.lit(0L)));
            for (Optimizer.Options options : List.of(Optimizer.Options.DEFAULT, Optimizer.Options.NO_PUSHDOWN)) {
                Optimizer optimizer = new Optimizer(name -> MEMORY, options);
                PlanNode once = optimizer.optimize(plan);
                assertEquals(2, Plans.nodes(once).stream().filter(PlanNode.Aggregate.class::isInstance).count(),
                        once::toString);
                assertEquals(once, optimizer.optimize(once), "a second pass changes nothing");
                assertEquals(rows(plan), rows(once));
            }
        }
    }
}
