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

package net.fyrql.core.vector;

import net.fyrql.core.type.DataType;
import net.fyrql.core.type.DataType.Decimal;
import net.fyrql.core.type.DataType.ListType;
import net.fyrql.core.type.DataType.MapType;
import net.fyrql.core.type.DataType.Scalar;
import net.fyrql.core.type.DataType.Struct;
import net.fyrql.core.value.Interval;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntUnaryOperator;

/**
 * Builders for every type, and the order, equality and hashing of values
 * inside vectors.
 * <p>
 * The order is a total order per type, the one DuckDB sorts by: numbers by
 * value, with {@code -0.0} equal to {@code 0.0} and NaN above everything;
 * strings and blobs by their bytes; UUIDs as unsigned 128-bit numbers;
 * intervals by their normalized form ({@link Interval});
 * structs field by field, lists element by element and then by length, maps
 * entry by entry. {@code NULL} inside a nested value sorts last. The callers
 * handle {@code NULL} at the top level; {@link #compare} must not see one.
 * Equality for grouping and join keys agrees with the order: values that
 * compare equal are one key, and {@link #hash} is the same for them.
 */
public final class Vectors {

    private Vectors() {
    }

    /** Returns a builder for a type with an initial capacity. */
    public static Vector.Builder builder(DataType type, int capacity) {
        if (type instanceof Decimal d) {
            return new DecimalVector.Builder(d, capacity);
        }
        if (type instanceof Struct s) {
            return new StructVector.Builder(s, capacity);
        }
        if (type instanceof ListType l) {
            return new ListVector.Builder(l, capacity);
        }
        if (type instanceof MapType m) {
            return new MapVector.Builder(m, capacity);
        }
        return switch ((Scalar) type) {
            case BOOLEAN -> new BooleanVector.Builder(capacity);
            case TINYINT -> new TinyIntVector.Builder(capacity);
            case SMALLINT -> new SmallIntVector.Builder(capacity);
            case INTEGER, DATE -> new IntVector.Builder(type, capacity);
            case BIGINT, TIMESTAMP, TIME, TIMESTAMPTZ -> new BigIntVector.Builder(type, capacity);
            case HUGEINT -> new HugeIntVector.Builder(capacity);
            case FLOAT -> new FloatVector.Builder(capacity);
            case DOUBLE -> new DoubleVector.Builder(capacity);
            case VARCHAR, JSON, BLOB -> new BytesVector.Builder(type, capacity);
            case UUID -> new UuidVector.Builder(capacity);
            case INTERVAL -> new IntervalVector.Builder(capacity);
        };
    }

    /** Builds a vector of a type from Java values, {@code null} for {@code NULL}. */
    public static Vector of(DataType type, List<?> values) {
        Vector.Builder b = builder(type, values.size());
        for (Object v : values) {
            b.append(v);
        }
        return b.build();
    }

    /** Builds a vector of a type from Java values, {@code null} for {@code NULL}. */
    public static Vector of(DataType type, Object... values) {
        return of(type, java.util.Arrays.asList(values));
    }

    /** Returns a vector of {@code NULL}s. */
    public static Vector nulls(DataType type, int size) {
        Vector.Builder b = builder(type, size);
        for (int i = 0; i < size; i++) {
            b.appendNull();
        }
        return b.build();
    }

    /**
     * Concatenates vectors of one type into one, without boxing; a single
     * vector comes back as it is. Flat values are copied array by array, the
     * mask of {@code NULL}s only from the vectors that have one.
     */
    public static Vector concat(DataType type, List<Vector> parts) {
        if (parts.size() == 1) {
            return parts.get(0);
        }
        int n = 0;
        for (Vector p : parts) {
            if (!p.type().equals(type)) {
                throw new IllegalArgumentException("A " + p.type() + " vector among " + type + " vectors");
            }
            n += p.size();
        }
        if (parts.isEmpty()) {
            return builder(type, 0).build();
        }
        boolean[] nulls = null;
        int at = 0;
        for (Vector p : parts) {
            if (p.hasNulls()) {
                if (nulls == null) {
                    nulls = new boolean[n];
                }
                for (int i = 0; i < p.size(); i++) {
                    nulls[at + i] = p.isNull(i);
                }
            }
            at += p.size();
        }
        int k = 0;
        switch (parts.get(0)) {
            case BooleanVector x -> {
                boolean[] values = new boolean[n];
                for (Vector p : parts) {
                    boolean[] y = ((BooleanVector) p).values;
                    System.arraycopy(y, 0, values, k, y.length);
                    k += y.length;
                }
                return new BooleanVector(values, nulls);
            }
            case TinyIntVector x -> {
                byte[] values = new byte[n];
                for (Vector p : parts) {
                    byte[] y = ((TinyIntVector) p).values;
                    System.arraycopy(y, 0, values, k, y.length);
                    k += y.length;
                }
                return new TinyIntVector(values, nulls);
            }
            case SmallIntVector x -> {
                short[] values = new short[n];
                for (Vector p : parts) {
                    short[] y = ((SmallIntVector) p).values;
                    System.arraycopy(y, 0, values, k, y.length);
                    k += y.length;
                }
                return new SmallIntVector(values, nulls);
            }
            case IntVector x -> {
                int[] values = new int[n];
                for (Vector p : parts) {
                    int[] y = ((IntVector) p).values;
                    System.arraycopy(y, 0, values, k, y.length);
                    k += y.length;
                }
                return new IntVector(type, values, nulls);
            }
            case BigIntVector x -> {
                long[] values = new long[n];
                for (Vector p : parts) {
                    long[] y = ((BigIntVector) p).values;
                    System.arraycopy(y, 0, values, k, y.length);
                    k += y.length;
                }
                return new BigIntVector(type, values, nulls);
            }
            case HugeIntVector x -> {
                long[] high = new long[n];
                long[] low = new long[n];
                for (Vector p : parts) {
                    HugeIntVector y = (HugeIntVector) p;
                    System.arraycopy(y.high, 0, high, k, y.high.length);
                    System.arraycopy(y.low, 0, low, k, y.low.length);
                    k += y.high.length;
                }
                return new HugeIntVector(high, low, nulls);
            }
            case FloatVector x -> {
                float[] values = new float[n];
                for (Vector p : parts) {
                    float[] y = ((FloatVector) p).values;
                    System.arraycopy(y, 0, values, k, y.length);
                    k += y.length;
                }
                return new FloatVector(values, nulls);
            }
            case DoubleVector x -> {
                double[] values = new double[n];
                for (Vector p : parts) {
                    double[] y = ((DoubleVector) p).values;
                    System.arraycopy(y, 0, values, k, y.length);
                    k += y.length;
                }
                return new DoubleVector(values, nulls);
            }
            case DecimalVector x when x.isSmall() -> {
                long[] values = new long[n];
                for (Vector p : parts) {
                    DecimalVector y = (DecimalVector) p;
                    if (y.small != null) {
                        System.arraycopy(y.small, 0, values, k, y.small.length);
                        k += y.small.length;
                    } else {
                        for (int i = 0; i < y.size(); i++) {
                            values[k++] = y.getUnscaledLong(i);
                        }
                    }
                }
                return new DecimalVector(x.type(), values, null, nulls);
            }
            case DecimalVector x -> {
                BigInteger[] values = new BigInteger[n];
                for (Vector p : parts) {
                    DecimalVector y = (DecimalVector) p;
                    if (y.big != null) {
                        System.arraycopy(y.big, 0, values, k, y.big.length);
                        k += y.big.length;
                    } else {
                        for (int i = 0; i < y.size(); i++) {
                            values[k++] = y.getUnscaled(i);
                        }
                    }
                }
                return new DecimalVector(x.type(), null, values, nulls);
            }
            case BytesVector x -> {
                if (sharedDictionary(parts) != null) {
                    int[] codes = new int[n];
                    for (Vector p : parts) {
                        int[] c = ((BytesVector) p).codes;
                        System.arraycopy(c, 0, codes, k, c.length);
                        k += c.length;
                    }
                    return new BytesVector(type, codes, x.dictionary, nulls);
                }
                int bytes = 0;
                for (Vector p : parts) {
                    BytesVector y = (BytesVector) p;
                    if (y.offsets != null) {
                        int[] o = y.offsets;
                        bytes += o[o.length - 1] - o[0];
                    } else {
                        for (int i = 0; i < y.size(); i++) {
                            bytes += y.flatLength(i);
                        }
                    }
                }
                byte[] data = new byte[bytes];
                int[] offsets = new int[n + 1];
                int used = 0;
                for (Vector p : parts) {
                    BytesVector y = (BytesVector) p;
                    if (y.offsets == null) {
                        // A dictionary is copied row by row, a NULL without bytes.
                        for (int i = 0; i < y.size(); i++) {
                            int length = y.flatLength(i);
                            System.arraycopy(y.data(), y.start(i), data, used, length);
                            offsets[k++] = used;
                            used += length;
                        }
                        continue;
                    }
                    int[] o = y.offsets;
                    int m = o.length - 1;
                    int from = o[0];
                    int length = o[m] - from;
                    System.arraycopy(y.data(), from, data, used, length);
                    int shift = used - from;
                    for (int i = 0; i < m; i++) {
                        offsets[k++] = o[i] + shift;
                    }
                    used += length;
                }
                offsets[n] = used;
                return new BytesVector(type, data, offsets, nulls);
            }
            case UuidVector x -> {
                long[] most = new long[n];
                long[] least = new long[n];
                for (Vector p : parts) {
                    UuidVector y = (UuidVector) p;
                    System.arraycopy(y.most, 0, most, k, y.most.length);
                    System.arraycopy(y.least, 0, least, k, y.least.length);
                    k += y.most.length;
                }
                return new UuidVector(most, least, nulls);
            }
            case IntervalVector x -> {
                int[] months = new int[n];
                int[] days = new int[n];
                long[] micros = new long[n];
                for (Vector p : parts) {
                    IntervalVector y = (IntervalVector) p;
                    System.arraycopy(y.months, 0, months, k, y.months.length);
                    System.arraycopy(y.days, 0, days, k, y.days.length);
                    System.arraycopy(y.micros, 0, micros, k, y.micros.length);
                    k += y.months.length;
                }
                return new IntervalVector(months, days, micros, nulls);
            }
            case StructVector x -> {
                List<Vector> children = new ArrayList<>(x.children().size());
                for (int f = 0; f < x.children().size(); f++) {
                    List<Vector> fields = new ArrayList<>(parts.size());
                    for (Vector p : parts) {
                        fields.add(((StructVector) p).child(f));
                    }
                    children.add(concat(x.type().fields().get(f).type(), fields));
                }
                return new StructVector(x.type(), children, nulls, n);
            }
            case ListVector x -> {
                int[] offsets = new int[n + 1];
                List<Vector> elements = new ArrayList<>(parts.size());
                int used = 0;
                for (Vector p : parts) {
                    ListVector y = (ListVector) p;
                    if (y.size() == 0) {
                        continue;
                    }
                    int from = y.start(0);
                    int to = y.end(y.size() - 1);
                    elements.add(range(y.child(), from, to));
                    for (int i = 0; i < y.size(); i++) {
                        offsets[k++] = used + y.start(i) - from;
                    }
                    used += to - from;
                }
                offsets[n] = used;
                return new ListVector(x.type(), offsets, concat(x.type().element(), elements), nulls);
            }
            case MapVector x -> {
                int[] offsets = new int[n + 1];
                List<Vector> keys = new ArrayList<>(parts.size());
                List<Vector> values = new ArrayList<>(parts.size());
                int used = 0;
                for (Vector p : parts) {
                    MapVector y = (MapVector) p;
                    if (y.size() == 0) {
                        continue;
                    }
                    int from = y.start(0);
                    int to = y.end(y.size() - 1);
                    keys.add(range(y.keys(), from, to));
                    values.add(range(y.values(), from, to));
                    for (int i = 0; i < y.size(); i++) {
                        offsets[k++] = used + y.start(i) - from;
                    }
                    used += to - from;
                }
                offsets[n] = used;
                return new MapVector(x.type(), offsets, concat(x.type().key(), keys), concat(x.type().value(), values),
                        nulls);
            }
        }
    }

    /** Returns the dictionary that all bytes vectors share, or {@code null} if one is flat or two differ. */
    private static BytesVector.Dictionary sharedDictionary(List<Vector> parts) {
        BytesVector.Dictionary d = ((BytesVector) parts.get(0)).dictionary;
        for (Vector p : parts) {
            if (d == null || ((BytesVector) p).dictionary != d) {
                return null;
            }
        }
        return d;
    }

    /** Returns the rows of a vector from one index to another, the vector itself if that is all of it. */
    private static Vector range(Vector v, int from, int to) {
        if (from == 0 && to == v.size()) {
            return v;
        }
        int[] rows = new int[to - from];
        for (int i = 0; i < rows.length; i++) {
            rows[i] = from + i;
        }
        return v.select(rows);
    }

    /**
     * Returns a vector with the values at the given rows, in that order, as
     * {@link Vector#select} does, except that a row of -1 gives
     * {@code NULL}. Nothing is boxed.
     */
    public static Vector gather(Vector v, int[] rows) {
        int n = rows.length;
        boolean[] nulls = null;
        boolean missing = false;
        for (int i = 0; i < n; i++) {
            int r = rows[i];
            if (r < 0 || v.isNull(r)) {
                if (nulls == null) {
                    nulls = new boolean[n];
                }
                nulls[i] = true;
                missing |= r < 0;
            }
        }
        if (!missing) {
            return v.select(rows);
        }
        // The value under a NULL from -1 stays the default of the array, as a builder leaves it.
        switch (v) {
            case BooleanVector x -> {
                boolean[] values = new boolean[n];
                for (int i = 0; i < n; i++) {
                    if (rows[i] >= 0) {
                        values[i] = x.getBoolean(rows[i]);
                    }
                }
                return new BooleanVector(values, nulls);
            }
            case TinyIntVector x -> {
                byte[] values = new byte[n];
                for (int i = 0; i < n; i++) {
                    if (rows[i] >= 0) {
                        values[i] = x.getByte(rows[i]);
                    }
                }
                return new TinyIntVector(values, nulls);
            }
            case SmallIntVector x -> {
                short[] values = new short[n];
                for (int i = 0; i < n; i++) {
                    if (rows[i] >= 0) {
                        values[i] = x.getShort(rows[i]);
                    }
                }
                return new SmallIntVector(values, nulls);
            }
            case IntVector x -> {
                int[] values = new int[n];
                for (int i = 0; i < n; i++) {
                    if (rows[i] >= 0) {
                        values[i] = x.getInt(rows[i]);
                    }
                }
                return new IntVector(x.type(), values, nulls);
            }
            case BigIntVector x -> {
                long[] values = new long[n];
                for (int i = 0; i < n; i++) {
                    if (rows[i] >= 0) {
                        values[i] = x.getLong(rows[i]);
                    }
                }
                return new BigIntVector(x.type(), values, nulls);
            }
            case HugeIntVector x -> {
                long[] high = new long[n];
                long[] low = new long[n];
                for (int i = 0; i < n; i++) {
                    if (rows[i] >= 0) {
                        high[i] = x.getHigh(rows[i]);
                        low[i] = x.getLow(rows[i]);
                    }
                }
                return new HugeIntVector(high, low, nulls);
            }
            case FloatVector x -> {
                float[] values = new float[n];
                for (int i = 0; i < n; i++) {
                    if (rows[i] >= 0) {
                        values[i] = x.getFloat(rows[i]);
                    }
                }
                return new FloatVector(values, nulls);
            }
            case DoubleVector x -> {
                double[] values = new double[n];
                for (int i = 0; i < n; i++) {
                    if (rows[i] >= 0) {
                        values[i] = x.getDouble(rows[i]);
                    }
                }
                return new DoubleVector(values, nulls);
            }
            case DecimalVector x when x.isSmall() -> {
                long[] values = new long[n];
                for (int i = 0; i < n; i++) {
                    if (rows[i] >= 0) {
                        values[i] = x.getUnscaledLong(rows[i]);
                    }
                }
                return new DecimalVector(x.type(), values, null, nulls);
            }
            case DecimalVector x -> {
                BigInteger[] values = new BigInteger[n];
                for (int i = 0; i < n; i++) {
                    values[i] = rows[i] >= 0 ? x.getUnscaled(rows[i]) : BigInteger.ZERO;
                }
                return new DecimalVector(x.type(), null, values, nulls);
            }
            case BytesVector x when x.codes != null && x.size() > 0 -> {
                // A NULL from -1 takes the code 0, whose bytes do not count.
                int[] codes = new int[n];
                for (int i = 0; i < n; i++) {
                    if (rows[i] >= 0) {
                        codes[i] = x.codes[rows[i]];
                    }
                }
                return new BytesVector(x.type(), codes, x.dictionary, nulls);
            }
            case BytesVector x -> {
                int[] offsets = new int[n + 1];
                int bytes = 0;
                for (int i = 0; i < n; i++) {
                    offsets[i] = bytes;
                    bytes += rows[i] >= 0 ? x.flatLength(rows[i]) : 0;
                }
                offsets[n] = bytes;
                byte[] data = new byte[bytes];
                for (int i = 0; i < n; i++) {
                    if (rows[i] >= 0) {
                        System.arraycopy(x.data(), x.start(rows[i]), data, offsets[i], offsets[i + 1] - offsets[i]);
                    }
                }
                return new BytesVector(x.type(), data, offsets, nulls);
            }
            case UuidVector x -> {
                long[] most = new long[n];
                long[] least = new long[n];
                for (int i = 0; i < n; i++) {
                    if (rows[i] >= 0) {
                        most[i] = x.getMost(rows[i]);
                        least[i] = x.getLeast(rows[i]);
                    }
                }
                return new UuidVector(most, least, nulls);
            }
            case IntervalVector x -> {
                int[] months = new int[n];
                int[] days = new int[n];
                long[] micros = new long[n];
                for (int i = 0; i < n; i++) {
                    if (rows[i] >= 0) {
                        months[i] = x.getMonths(rows[i]);
                        days[i] = x.getDays(rows[i]);
                        micros[i] = x.getMicros(rows[i]);
                    }
                }
                return new IntervalVector(months, days, micros, nulls);
            }
            case StructVector x -> {
                // A NULL struct has NULL in every field.
                List<Vector> children = new ArrayList<>(x.children().size());
                for (Vector child : x.children()) {
                    children.add(gather(child, rows));
                }
                return new StructVector(x.type(), children, nulls, n);
            }
            case ListVector x -> {
                int[] offsets = new int[n + 1];
                int[] elements = elements(rows, offsets, x::start, x::length);
                return new ListVector(x.type(), offsets, x.child().select(elements), nulls);
            }
            case MapVector x -> {
                int[] offsets = new int[n + 1];
                int[] entries = elements(rows, offsets, x::start, x::length);
                return new MapVector(x.type(), offsets, x.keys().select(entries), x.values().select(entries), nulls);
            }
        }
    }

    /**
     * Gathers rows of several vectors of one type into one vector: row
     * {@code i} of the result is row {@code rowOf[from + i]} of the vector
     * {@code partOf[from + i]}, up to {@code to}. Flat values are copied
     * without boxing; nested ones are selected in runs of rows of one vector.
     */
    public static Vector gather(DataType type, List<Vector> parts, int[] partOf, int[] rowOf, int from, int to) {
        int n = to - from;
        if (n == 0) {
            return builder(type, 0).build();
        }
        Vector[] ps = parts.toArray(new Vector[0]);
        for (Vector p : ps) {
            if (!p.type().equals(type)) {
                throw new IllegalArgumentException("A " + p.type() + " vector among " + type + " vectors");
            }
        }
        if (ps[0] instanceof StructVector || ps[0] instanceof ListVector || ps[0] instanceof MapVector) {
            List<Vector> runs = new ArrayList<>();
            for (int i = from; i < to;) {
                int p = partOf[i];
                int j = i + 1;
                while (j < to && partOf[j] == p) {
                    j++;
                }
                runs.add(ps[p].select(java.util.Arrays.copyOfRange(rowOf, i, j)));
                i = j;
            }
            return concat(type, runs);
        }
        boolean[] nulls = null;
        for (int i = 0; i < n; i++) {
            if (ps[partOf[from + i]].isNull(rowOf[from + i])) {
                if (nulls == null) {
                    nulls = new boolean[n];
                }
                nulls[i] = true;
            }
        }
        switch (ps[0]) {
            case BooleanVector x -> {
                boolean[] values = new boolean[n];
                for (int i = 0; i < n; i++) {
                    values[i] = ((BooleanVector) ps[partOf[from + i]]).values[rowOf[from + i]];
                }
                return new BooleanVector(values, nulls);
            }
            case TinyIntVector x -> {
                byte[] values = new byte[n];
                for (int i = 0; i < n; i++) {
                    values[i] = ((TinyIntVector) ps[partOf[from + i]]).values[rowOf[from + i]];
                }
                return new TinyIntVector(values, nulls);
            }
            case SmallIntVector x -> {
                short[] values = new short[n];
                for (int i = 0; i < n; i++) {
                    values[i] = ((SmallIntVector) ps[partOf[from + i]]).values[rowOf[from + i]];
                }
                return new SmallIntVector(values, nulls);
            }
            case IntVector x -> {
                int[][] arrays = new int[ps.length][];
                for (int p = 0; p < ps.length; p++) {
                    arrays[p] = ((IntVector) ps[p]).values;
                }
                int[] values = new int[n];
                for (int i = 0; i < n; i++) {
                    values[i] = arrays[partOf[from + i]][rowOf[from + i]];
                }
                return new IntVector(type, values, nulls);
            }
            case BigIntVector x -> {
                long[][] arrays = new long[ps.length][];
                for (int p = 0; p < ps.length; p++) {
                    arrays[p] = ((BigIntVector) ps[p]).values;
                }
                long[] values = new long[n];
                for (int i = 0; i < n; i++) {
                    values[i] = arrays[partOf[from + i]][rowOf[from + i]];
                }
                return new BigIntVector(type, values, nulls);
            }
            case HugeIntVector x -> {
                long[] high = new long[n];
                long[] low = new long[n];
                for (int i = 0; i < n; i++) {
                    HugeIntVector y = (HugeIntVector) ps[partOf[from + i]];
                    high[i] = y.high[rowOf[from + i]];
                    low[i] = y.low[rowOf[from + i]];
                }
                return new HugeIntVector(high, low, nulls);
            }
            case FloatVector x -> {
                float[] values = new float[n];
                for (int i = 0; i < n; i++) {
                    values[i] = ((FloatVector) ps[partOf[from + i]]).values[rowOf[from + i]];
                }
                return new FloatVector(values, nulls);
            }
            case DoubleVector x -> {
                double[][] arrays = new double[ps.length][];
                for (int p = 0; p < ps.length; p++) {
                    arrays[p] = ((DoubleVector) ps[p]).values;
                }
                double[] values = new double[n];
                for (int i = 0; i < n; i++) {
                    values[i] = arrays[partOf[from + i]][rowOf[from + i]];
                }
                return new DoubleVector(values, nulls);
            }
            case DecimalVector x -> {
                boolean small = true;
                for (Vector p : ps) {
                    small &= ((DecimalVector) p).small != null;
                }
                if (small) {
                    long[][] arrays = new long[ps.length][];
                    for (int p = 0; p < ps.length; p++) {
                        arrays[p] = ((DecimalVector) ps[p]).small;
                    }
                    long[] values = new long[n];
                    for (int i = 0; i < n; i++) {
                        values[i] = arrays[partOf[from + i]][rowOf[from + i]];
                    }
                    return new DecimalVector(x.type(), values, null, nulls);
                }
                BigInteger[] values = new BigInteger[n];
                for (int i = 0; i < n; i++) {
                    values[i] = ((DecimalVector) ps[partOf[from + i]]).getUnscaled(rowOf[from + i]);
                }
                return new DecimalVector(x.type(), null, values, nulls);
            }
            case BytesVector x when sharedDictionary(parts) != null -> {
                int[] codes = new int[n];
                for (int i = 0; i < n; i++) {
                    codes[i] = ((BytesVector) ps[partOf[from + i]]).codes[rowOf[from + i]];
                }
                return new BytesVector(type, codes, x.dictionary, nulls);
            }
            case BytesVector x -> {
                int[] offsets = new int[n + 1];
                int bytes = 0;
                for (int i = 0; i < n; i++) {
                    offsets[i] = bytes;
                    bytes += ((BytesVector) ps[partOf[from + i]]).flatLength(rowOf[from + i]);
                }
                offsets[n] = bytes;
                byte[] data = new byte[bytes];
                for (int i = 0; i < n; i++) {
                    BytesVector y = (BytesVector) ps[partOf[from + i]];
                    int r = rowOf[from + i];
                    System.arraycopy(y.data(), y.start(r), data, offsets[i], offsets[i + 1] - offsets[i]);
                }
                return new BytesVector(type, data, offsets, nulls);
            }
            case UuidVector x -> {
                long[] most = new long[n];
                long[] least = new long[n];
                for (int i = 0; i < n; i++) {
                    UuidVector y = (UuidVector) ps[partOf[from + i]];
                    most[i] = y.most[rowOf[from + i]];
                    least[i] = y.least[rowOf[from + i]];
                }
                return new UuidVector(most, least, nulls);
            }
            case IntervalVector x -> {
                int[] months = new int[n];
                int[] days = new int[n];
                long[] micros = new long[n];
                for (int i = 0; i < n; i++) {
                    IntervalVector y = (IntervalVector) ps[partOf[from + i]];
                    int r = rowOf[from + i];
                    months[i] = y.months[r];
                    days[i] = y.days[r];
                    micros[i] = y.micros[r];
                }
                return new IntervalVector(months, days, micros, nulls);
            }
            case StructVector x -> throw new AssertionError();
            case ListVector x -> throw new AssertionError();
            case MapVector x -> throw new AssertionError();
        }
    }

    /**
     * Fills the offsets of the gathered rows of a list or map vector, an
     * empty range for -1, and returns the indexes of their elements.
     */
    private static int[] elements(int[] rows, int[] offsets, IntUnaryOperator start, IntUnaryOperator length) {
        int n = rows.length;
        int total = 0;
        for (int i = 0; i < n; i++) {
            offsets[i] = total;
            total += rows[i] >= 0 ? length.applyAsInt(rows[i]) : 0;
        }
        offsets[n] = total;
        int[] elements = new int[total];
        int k = 0;
        for (int r : rows) {
            if (r >= 0) {
                for (int i = start.applyAsInt(r), end = i + length.applyAsInt(r); i < end; i++) {
                    elements[k++] = i;
                }
            }
        }
        return elements;
    }

    /**
     * Compares the values at two rows of two vectors of the same type;
     * neither may be {@code NULL}.
     */
    public static int compare(Vector a, int rowA, Vector b, int rowB) {
        switch (a) {
            case BooleanVector x -> {
                return Boolean.compare(x.getBoolean(rowA), ((BooleanVector) b).getBoolean(rowB));
            }
            case TinyIntVector x -> {
                return Byte.compare(x.getByte(rowA), ((TinyIntVector) b).getByte(rowB));
            }
            case SmallIntVector x -> {
                return Short.compare(x.getShort(rowA), ((SmallIntVector) b).getShort(rowB));
            }
            case IntVector x -> {
                return Integer.compare(x.getInt(rowA), ((IntVector) b).getInt(rowB));
            }
            case BigIntVector x -> {
                return Long.compare(x.getLong(rowA), ((BigIntVector) b).getLong(rowB));
            }
            case HugeIntVector x -> {
                HugeIntVector y = (HugeIntVector) b;
                return HugeIntVector.compare(x.getHigh(rowA), x.getLow(rowA), y.getHigh(rowB), y.getLow(rowB));
            }
            case FloatVector x -> {
                return compare(x.getFloat(rowA), ((FloatVector) b).getFloat(rowB));
            }
            case DoubleVector x -> {
                return compare(x.getDouble(rowA), ((DoubleVector) b).getDouble(rowB));
            }
            case DecimalVector x -> {
                DecimalVector y = (DecimalVector) b;
                if (x.type().scale() != y.type().scale()) {
                    return x.getBigDecimal(rowA).compareTo(y.getBigDecimal(rowB));
                }
                if (x.isSmall() && y.isSmall()) {
                    return Long.compare(x.getUnscaledLong(rowA), y.getUnscaledLong(rowB));
                }
                return x.getUnscaled(rowA).compareTo(y.getUnscaled(rowB));
            }
            case BytesVector x -> {
                return BytesVector.compare(x, rowA, (BytesVector) b, rowB);
            }
            case UuidVector x -> {
                UuidVector y = (UuidVector) b;
                return UuidVector.compare(x.getMost(rowA), x.getLeast(rowA), y.getMost(rowB), y.getLeast(rowB));
            }
            case IntervalVector x -> {
                IntervalVector y = (IntervalVector) b;
                return Interval.compare(x.getMonths(rowA), x.getDays(rowA), x.getMicros(rowA), y.getMonths(rowB),
                        y.getDays(rowB), y.getMicros(rowB));
            }
            case StructVector x -> {
                StructVector y = (StructVector) b;
                for (int f = 0; f < x.children().size(); f++) {
                    int c = compareNullable(x.child(f), rowA, y.child(f), rowB);
                    if (c != 0) {
                        return c;
                    }
                }
                return 0;
            }
            case ListVector x -> {
                ListVector y = (ListVector) b;
                int n = Math.min(x.length(rowA), y.length(rowB));
                for (int i = 0; i < n; i++) {
                    int c = compareNullable(x.child(), x.start(rowA) + i, y.child(), y.start(rowB) + i);
                    if (c != 0) {
                        return c;
                    }
                }
                return Integer.compare(x.length(rowA), y.length(rowB));
            }
            case MapVector x -> {
                MapVector y = (MapVector) b;
                int n = Math.min(x.length(rowA), y.length(rowB));
                for (int i = 0; i < n; i++) {
                    int c = compareNullable(x.keys(), x.start(rowA) + i, y.keys(), y.start(rowB) + i);
                    if (c == 0) {
                        c = compareNullable(x.values(), x.start(rowA) + i, y.values(), y.start(rowB) + i);
                    }
                    if (c != 0) {
                        return c;
                    }
                }
                return Integer.compare(x.length(rowA), y.length(rowB));
            }
        }
    }

    /** Compares two rows where either may be {@code NULL}, which sorts last. */
    public static int compareNullable(Vector a, int rowA, Vector b, int rowB) {
        boolean nullA = a.isNull(rowA);
        boolean nullB = b.isNull(rowB);
        if (nullA || nullB) {
            return nullA == nullB ? 0 : nullA ? 1 : -1;
        }
        return compare(a, rowA, b, rowB);
    }

    /** The order of doubles: by value, {@code -0.0} equal to {@code 0.0}, NaN above everything. */
    public static int compare(double x, double y) {
        if (x < y) {
            return -1;
        }
        if (x > y) {
            return 1;
        }
        if (x == y) {
            return 0;
        }
        boolean nanX = Double.isNaN(x);
        boolean nanY = Double.isNaN(y);
        return nanX == nanY ? 0 : nanX ? 1 : -1;
    }

    /** The order of floats, as for doubles. */
    public static int compare(float x, float y) {
        if (x < y) {
            return -1;
        }
        if (x > y) {
            return 1;
        }
        if (x == y) {
            return 0;
        }
        boolean nanX = Float.isNaN(x);
        boolean nanY = Float.isNaN(y);
        return nanX == nanY ? 0 : nanX ? 1 : -1;
    }

    /** Tells whether two rows hold the same key value; {@code NULL} equals only {@code NULL}. */
    public static boolean equal(Vector a, int rowA, Vector b, int rowB) {
        return compareNullable(a, rowA, b, rowB) == 0;
    }

    /** The hash of a float in {@link #hash(Vector, int)}: all NaNs alike, {@code -0.0} as {@code 0.0}. */
    public static int hash(float f) {
        return Float.isNaN(f) ? 0x7fc00000 : Float.floatToIntBits(f == 0 ? 0.0f : f);
    }

    /** The hash of a double in {@link #hash(Vector, int)}: all NaNs alike, {@code -0.0} as {@code 0.0}. */
    public static int hash(double d) {
        return Long.hashCode(Double.isNaN(d) ? 0x7ff8000000000000L : Double.doubleToLongBits(d == 0 ? 0.0 : d));
    }

    /**
     * The hash of a decimal of at most 18 digits in {@link #hash(Vector, int)}:
     * the hash of {@code BigInteger} of the unscaled value without trailing
     * zeros, times 31, plus the remaining scale, computed without a
     * {@code BigInteger}.
     */
    public static int hashDecimal(long unscaled, int scale) {
        while (scale > 0 && unscaled != 0 && unscaled % 10 == 0) {
            unscaled /= 10;
            scale--;
        }
        // BigInteger.hashCode: 31 * h + word over the 32-bit words of the magnitude, most significant first,
        // without leading zero words, times the sign.
        long magnitude = Math.abs(unscaled);
        int high = (int) (magnitude >>> 32);
        int low = (int) magnitude;
        int h = high != 0 ? 31 * high + low : low;
        return h * Long.signum(unscaled) * 31 + (unscaled == 0 ? 0 : scale);
    }

    /** Returns a hash of the value at a row that agrees with {@link #equal}; 0 for {@code NULL}. */
    public static int hash(Vector v, int row) {
        if (v.isNull(row)) {
            return 0;
        }
        switch (v) {
            case BooleanVector x -> {
                return x.getBoolean(row) ? 1231 : 1237;
            }
            case TinyIntVector x -> {
                return x.getByte(row);
            }
            case SmallIntVector x -> {
                return x.getShort(row);
            }
            case IntVector x -> {
                return x.getInt(row);
            }
            case BigIntVector x -> {
                return Long.hashCode(x.getLong(row));
            }
            case HugeIntVector x -> {
                return Long.hashCode(x.getHigh(row)) * 31 + Long.hashCode(x.getLow(row));
            }
            case FloatVector x -> {
                return hash(x.getFloat(row));
            }
            case DoubleVector x -> {
                return hash(x.getDouble(row));
            }
            case DecimalVector x when x.isSmall() -> {
                return hashDecimal(x.getUnscaledLong(row), x.type().scale());
            }
            case DecimalVector x -> {
                // Across scales the same number must hash alike, so hash the value without trailing zeros.
                BigInteger unscaled = x.getUnscaled(row);
                int scale = x.type().scale();
                while (scale > 0 && unscaled.signum() != 0 && unscaled.mod(BigInteger.TEN).signum() == 0) {
                    unscaled = unscaled.divide(BigInteger.TEN);
                    scale--;
                }
                return unscaled.hashCode() * 31 + (unscaled.signum() == 0 ? 0 : scale);
            }
            case BytesVector x -> {
                return x.hash(row);
            }
            case UuidVector x -> {
                return Long.hashCode(x.getMost(row)) * 31 + Long.hashCode(x.getLeast(row));
            }
            case IntervalVector x -> {
                return Interval.hash(x.getMonths(row), x.getDays(row), x.getMicros(row));
            }
            case StructVector x -> {
                int h = 1;
                for (Vector child : x.children()) {
                    h = 31 * h + hash(child, row);
                }
                return h;
            }
            case ListVector x -> {
                int h = 1;
                for (int i = x.start(row); i < x.end(row); i++) {
                    h = 31 * h + hash(x.child(), i);
                }
                return h;
            }
            case MapVector x -> {
                int h = 7;
                for (int i = x.start(row); i < x.end(row); i++) {
                    h = 31 * h + hash(x.keys(), i);
                    h = 31 * h + hash(x.values(), i);
                }
                return h;
            }
        }
    }
}
