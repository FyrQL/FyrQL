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

import net.fyrql.core.expr.Expression;
import net.fyrql.core.expr.Expressions;
import net.fyrql.core.plan.PlanNode;
import net.fyrql.core.plan.PlanNode.AggregateCall;
import net.fyrql.core.plan.PlanNode.AggregateFunction;
import net.fyrql.core.plan.PlanNode.NamedExpression;
import net.fyrql.core.plan.Plans;
import net.fyrql.core.type.DataType;
import net.fyrql.core.type.Schema;

import java.util.ArrayList;
import java.util.List;

/**
 * Lets the aggregates with {@code DISTINCT} run as the others do: grouped
 * on all threads, in the budget and spilling, instead of in a set of the
 * values seen per group on one thread.
 * <ul>
 * <li>{@code min}, {@code max}, {@code bool_and} and {@code bool_or} drop
 * their {@code DISTINCT}, which does not change their results.</li>
 * <li>An aggregation whose other {@code DISTINCT} aggregates are
 * {@code count}, {@code sum} or {@code avg} of one and the same column
 * {@code x}, without filter and order, runs in two steps: the rows are
 * grouped by the keys and {@code x}, and these groups by the keys, where
 * the aggregates take {@code x} without {@code DISTINCT}:
 * {@code SELECT g, count(*), count(DISTINCT x) ... GROUP BY g} becomes
 * {@code SELECT g, coalesce(CAST(sum(c) AS BIGINT), 0), count(x) FROM
 * (SELECT g, x, count(*) AS c ... GROUP BY g, x) GROUP BY g}. The other
 * aggregates must be parts of their results: {@code count(*)} and
 * {@code count} are the sums of their counts per group of the first step,
 * {@code sum} the sum of its sums, {@code min} and {@code max} those of
 * theirs, the latter not over floating point numbers, intervals and nested
 * values, whose equal values may differ, so that the first of them could
 * be another one. Otherwise the aggregation stays as it is.</li>
 * </ul>
 * The groups of the second step come in the order of their first rows,
 * since the first group of the first step comes from the first row of a
 * group; {@code sum} and {@code avg} of the distinct values add them in the
 * order in which they first come, as the set of the values seen does. The
 * result has the names and types of the aggregation, the counts through a
 * projection. The rule runs last, on the aggregations the engine runs, and
 * a plan it has rewritten stays as it is.
 */
final class DistinctAggregation {

    private DistinctAggregation() {
    }

    /** Rewrites the aggregations with {@code DISTINCT} of a plan, bottom-up. */
    static PlanNode split(PlanNode plan) {
        List<PlanNode> children = new ArrayList<>();
        boolean changed = false;
        for (PlanNode child : plan.children()) {
            PlanNode split = split(child);
            changed |= split != child;
            children.add(split);
        }
        PlanNode node = changed ? Plans.withChildren(plan, children) : plan;
        return node instanceof PlanNode.Aggregate a ? rewrite(a) : node;
    }

    private static PlanNode rewrite(PlanNode.Aggregate aggregate) {
        List<AggregateCall> calls = new ArrayList<>();
        boolean dropped = false;
        int x = -1;
        for (AggregateCall call : aggregate.aggregates()) {
            if (call.distinct() && withoutEffect(call.function())) {
                call = new AggregateCall(call.function(), call.column(), false, call.name(), call.separator(),
                        call.orderBy(), call.filter(), call.second(), call.fractions());
                dropped = true;
            } else if (call.distinct()) {
                x = call.column();
            }
            calls.add(call);
        }
        PlanNode.Aggregate a = dropped ? new PlanNode.Aggregate(aggregate.input(), aggregate.groupColumns(), calls)
                : aggregate;
        if (x < 0 || !splittable(a, x)) {
            return a;
        }
        List<Integer> groups = a.groupColumns();
        List<Integer> innerGroups = new ArrayList<>(groups);
        int innerX = groups.indexOf(x);
        if (innerX < 0) {
            innerX = innerGroups.size();
            innerGroups.add(x);
        }
        List<AggregateCall> parts = new ArrayList<>();
        List<AggregateCall> outer = new ArrayList<>();
        for (AggregateCall call : calls) {
            if (call.distinct()) {
                outer.add(new AggregateCall(call.function(), innerX, false, call.name()));
                continue;
            }
            int part = innerGroups.size() + parts.size();
            parts.add(new AggregateCall(call.function(), call.column(), false, call.name(), null, List.of(),
                    call.filter()));
            AggregateFunction merge = switch (call.function()) {
                case COUNT_STAR, COUNT, SUM -> AggregateFunction.SUM;
                default -> call.function();
            };
            outer.add(new AggregateCall(merge, part, false, call.name()));
        }
        PlanNode.Aggregate first = new PlanNode.Aggregate(a.input(), innerGroups, parts);
        List<Integer> outerGroups = new ArrayList<>();
        for (int k = 0; k < groups.size(); k++) {
            outerGroups.add(k);
        }
        PlanNode.Aggregate second = new PlanNode.Aggregate(first, outerGroups, outer);
        Schema result = a.schema();
        Schema split = second.schema();
        List<NamedExpression> columns = new ArrayList<>();
        boolean identity = true;
        for (int c = 0; c < result.size(); c++) {
            Expression e = Expressions.col(split, c);
            if (c >= groups.size() && counts(calls.get(c - groups.size()))) {
                e = Expressions.coalesce(new Expression.Cast(e, DataType.BIGINT), Expressions.lit(0L));
                identity = false;
            }
            if (!e.type().equals(result.type(c))) {
                return a; // a sum whose type changes when summed again
            }
            columns.add(new NamedExpression(result.name(c), e));
        }
        return identity ? second : new PlanNode.Project(second, columns);
    }

    /** Tells whether {@code DISTINCT} does not change the result of an aggregate. */
    private static boolean withoutEffect(AggregateFunction function) {
        return switch (function) {
            case MIN, MAX, BOOL_AND, BOOL_OR -> true;
            default -> false;
        };
    }

    /** Tells whether the aggregation can run in two steps with the distinct values of column {@code x}. */
    private static boolean splittable(PlanNode.Aggregate a, int x) {
        Schema in = a.input().schema();
        for (AggregateCall call : a.aggregates()) {
            if (call.distinct()) {
                boolean plain = call.column() == x && call.second() < 0 && call.filter() < 0
                        && call.orderBy().isEmpty();
                if (!plain || !switch (call.function()) {
                    case COUNT, SUM, AVG -> true;
                    default -> false;
                }) {
                    return false;
                }
                continue;
            }
            if (!call.orderBy().isEmpty() || call.second() >= 0) {
                return false;
            }
            boolean part = switch (call.function()) {
                case COUNT_STAR, COUNT, SUM -> true;
                case MIN, MAX -> identical(in.type(call.column()));
                default -> false;
            };
            if (!part) {
                return false;
            }
        }
        return true;
    }

    /** Tells whether equal values of a type are the same values, so that the first of them is the one. */
    private static boolean identical(DataType type) {
        return !type.isFloatingPoint() && !type.isNested() && type != DataType.INTERVAL;
    }

    private static boolean counts(AggregateCall call) {
        return !call.distinct()
                && (call.function() == AggregateFunction.COUNT_STAR || call.function() == AggregateFunction.COUNT);
    }
}
