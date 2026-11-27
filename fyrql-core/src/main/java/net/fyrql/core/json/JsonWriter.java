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
import net.fyrql.core.type.DataType.Scalar;
import net.fyrql.core.value.Casts;
import net.fyrql.core.value.Conversions;

import java.math.BigDecimal;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

/**
 * Writes values as JSON text, as DuckDB 1.5.6 does in {@code to_json} and
 * in a cast to {@code JSON}, without whitespace. {@code NULL} inside a
 * nested value is {@code null}; a boolean and an integer are written as
 * such, a {@code FLOAT} and a {@code DOUBLE} by {@link #formatDouble}, a
 * {@code DECIMAL} of a precision up to 15 likewise as a double, a wider
 * one exactly with its scale. A {@code LIST} is an array, a {@code STRUCT}
 * an object of its fields, a {@code MAP} an object whose keys are the text
 * of the keys. A {@code JSON} value is taken as it is, or minimized if
 * asked to; any other value is the string of its text, in the time zone
 * given for a {@code TIMESTAMP WITH TIME ZONE}.
 */
public final class JsonWriter {

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    /** The largest precision of a {@code DECIMAL} that is written as a double. */
    private static final int DOUBLE_DECIMAL_PRECISION = 15;

    private JsonWriter() {
    }

    /**
     * Returns the JSON text of a value of a type, or {@code null} for
     * {@code NULL}; a {@code JSON} value inside it is minimized if asked to.
     */
    public static String write(Object value, DataType type, ZoneId zone, boolean minify) {
        if (value == null) {
            return null;
        }
        if (type == DataType.JSON && !minify) {
            return (String) value;
        }
        StringBuilder b = new StringBuilder();
        write(value, type, zone, minify, b);
        return b.toString();
    }

    private static void write(Object value, DataType type, ZoneId zone, boolean minify, StringBuilder b) {
        if (value == null) {
            b.append("null");
            return;
        }
        if (type instanceof DataType.Decimal d) {
            BigDecimal v = (BigDecimal) value;
            b.append(d.precision() <= DOUBLE_DECIMAL_PRECISION ? formatDouble(v.doubleValue()) : v.toPlainString());
            return;
        }
        if (type instanceof DataType.ListType l) {
            b.append('[');
            int i = 0;
            for (Object element : (List<?>) value) {
                if (i++ > 0) {
                    b.append(',');
                }
                write(element, l.element(), zone, minify, b);
            }
            b.append(']');
            return;
        }
        if (type instanceof DataType.Struct s) {
            List<?> values = (List<?>) value;
            b.append('{');
            for (int i = 0; i < values.size(); i++) {
                if (i > 0) {
                    b.append(',');
                }
                quote(s.fields().get(i).name(), b);
                b.append(':');
                write(values.get(i), s.fields().get(i).type(), zone, minify, b);
            }
            b.append('}');
            return;
        }
        if (type instanceof DataType.MapType m) {
            b.append('{');
            int i = 0;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) {
                if (i++ > 0) {
                    b.append(',');
                }
                quote(Casts.format(e.getKey(), m.key(), zone), b);
                b.append(':');
                write(e.getValue(), m.value(), zone, minify, b);
            }
            b.append('}');
            return;
        }
        switch ((Scalar) type) {
            case BOOLEAN, TINYINT, SMALLINT, INTEGER, BIGINT, HUGEINT -> b.append(value);
            case FLOAT -> b.append(formatDouble((Float) value));
            case DOUBLE -> b.append(formatDouble((Double) value));
            case VARCHAR -> quote((String) value, b);
            case JSON -> b.append(minify ? JsonText.minify((String) value) : (String) value);
            default -> quote(Casts.format(value, type, zone), b);
        }
    }

    /**
     * Formats a double as DuckDB writes it in JSON text: in the shortest form
     * that reads back as the same double, in decimal notation if the decimal
     * exponent lies from -6 to 20 and with a {@code .0} if it is whole,
     * otherwise as {@code 1.5e-7}; {@code NaN}, {@code Infinity} and
     * {@code -Infinity} as such.
     */
    public static String formatDouble(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            return Double.toString(d);
        }
        if (d == 0) {
            return 1 / d < 0 ? "-0.0" : "0.0";
        }
        double a = Math.abs(d);
        BigDecimal v = new BigDecimal(Double.toString(a));
        if (a < Double.MIN_NORMAL) {
            v = Conversions.shortest(v, x -> Double.parseDouble(x.toString()) == a);
        }
        v = v.stripTrailingZeros();
        String digits = v.unscaledValue().toString();
        int exponent = digits.length() - 1 - v.scale();
        String sign = d < 0 ? "-" : "";
        if (exponent >= -6 && exponent <= 20) {
            String plain = v.toPlainString();
            return sign + (plain.indexOf('.') < 0 ? plain + ".0" : plain);
        }
        return sign + digits.charAt(0) + (digits.length() > 1 ? "." + digits.substring(1) : "") + "e" + exponent;
    }

    /** Returns a string as a JSON string. */
    public static String quote(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2);
        quote(s, b);
        return b.toString();
    }

    /**
     * Writes a string as a JSON string: with {@code \"}, {@code \\}, the short
     * escapes of backspace, form feed, line feed, carriage return and tab, and
     * {@code \}{@code u00XX} with upper-case digits for the other control
     * characters; every other character is written as it is.
     */
    public static void quote(String s, StringBuilder b) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) {
                        b.append("\\u00").append(HEX[c >> 4]).append(HEX[c & 0xf]);
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        b.append('"');
    }
}
