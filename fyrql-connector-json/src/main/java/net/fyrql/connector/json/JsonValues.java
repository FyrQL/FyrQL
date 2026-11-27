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

package net.fyrql.connector.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import net.fyrql.core.json.JsonWriter;

import java.io.IOException;

/**
 * Writes JSON values as text, as DuckDB writes its type {@code JSON}:
 * without whitespace, strings with only {@code "}, {@code \} and control
 * characters escaped, numbers with a fraction in the shortest form that
 * reads back as the same double, in decimal notation if the exponent lies
 * from -6 to 20 and with a {@code .0} if they are whole, otherwise as
 * {@code 1.5e-7}.
 */
final class JsonValues {

    private JsonValues() {
    }

    /** Returns the text of the value at the current token and moves to its last token. */
    static String text(JsonParser p) throws IOException {
        StringBuilder b = new StringBuilder();
        write(p, b);
        return b.toString();
    }

    private static void write(JsonParser p, StringBuilder b) throws IOException {
        JsonToken t = p.currentToken();
        switch (t) {
            case START_OBJECT -> {
                b.append('{');
                boolean first = true;
                String name;
                while ((name = p.nextFieldName()) != null) {
                    if (!first) {
                        b.append(',');
                    }
                    first = false;
                    string(name, b);
                    b.append(':');
                    p.nextToken();
                    write(p, b);
                }
                b.append('}');
            }
            case START_ARRAY -> {
                b.append('[');
                boolean first = true;
                while (p.nextToken() != JsonToken.END_ARRAY) {
                    if (!first) {
                        b.append(',');
                    }
                    first = false;
                    write(p, b);
                }
                b.append(']');
            }
            case VALUE_STRING -> string(p.getText(), b);
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> b.append(number(p));
            case VALUE_TRUE -> b.append("true");
            case VALUE_FALSE -> b.append("false");
            case VALUE_NULL -> b.append("null");
            default -> throw new IllegalStateException("Not the start of a value: " + t);
        }
    }

    /** Returns the text of the number at the current token. */
    static String number(JsonParser p) throws IOException {
        if (p.currentToken() == JsonToken.VALUE_NUMBER_INT) {
            return p.getText();
        }
        return formatDouble(p.getDoubleValue());
    }

    /** Formats a double as DuckDB writes it in JSON text. */
    static String formatDouble(double d) {
        return JsonWriter.formatDouble(d);
    }

    /** Writes a string as a JSON string. */
    static void string(String s, StringBuilder b) {
        JsonWriter.quote(s, b);
    }
}
