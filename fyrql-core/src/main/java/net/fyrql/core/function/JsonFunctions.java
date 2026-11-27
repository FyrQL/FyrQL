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

package net.fyrql.core.function;

import net.fyrql.core.expr.Expression;
import net.fyrql.core.json.JsonPath;
import net.fyrql.core.json.JsonText;
import net.fyrql.core.json.JsonWriter;
import net.fyrql.core.type.DataType;
import net.fyrql.core.value.ConversionException;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * The JSON functions of DuckDB 1.5.6, over {@code JSON} and over
 * {@code VARCHAR} that holds JSON text; a value of any other type is cast
 * to {@code JSON} first, as DuckDB casts it implicitly. A path is a
 * {@code VARCHAR} as {@link JsonPath} reads it, for {@code json_extract}
 * and {@code json_extract_string} also an integer index, or a list of
 * paths, which gives a list of results; a constant path is read when the
 * query is bound, so that a path that is none fails there.
 */
final class JsonFunctions {

    private JsonFunctions() {
    }

    /** What a function of a path computes from a JSON text and a path. */
    private interface PathBody {
        Object apply(String text, JsonPath path);
    }

    static List<ScalarFunction> all() {
        List<ScalarFunction> all = new ArrayList<>();
        PathFunction extract = new PathFunction("json_extract", DataType.JSON, false, true, JsonText::extract, null);
        PathFunction extractString = new PathFunction("json_extract_string", DataType.VARCHAR, false, true,
                JsonText::extractString, null);
        all.add(extract);
        all.add(extract.alias("json_extract_path"));
        all.add(extractString);
        all.add(extractString.alias("json_extract_path_text"));
        all.add(new PathFunction("json_exists", DataType.BOOLEAN, false, false, JsonText::exists, null));
        all.add(new PathFunction("json_type", DataType.VARCHAR, true, false, JsonText::type, null));
        all.add(new PathFunction("json_array_length", DataType.BIGINT, true, false, JsonText::arrayLength, null));
        all.add(new PathFunction("json_keys", DataType.listOf(DataType.VARCHAR), true, false, JsonText::keys, null));
        all.add(VALID);
        all.add(JSON);
        all.add(new ValueFunction("to_json", ValueFunction.Kind.ONE, ZoneOffset.UTC));
        all.add(new ValueFunction("json_quote", ValueFunction.Kind.ONE, ZoneOffset.UTC));
        all.add(new ValueFunction("array_to_json", ValueFunction.Kind.LIST, ZoneOffset.UTC));
        all.add(new ValueFunction("row_to_json", ValueFunction.Kind.STRUCT, ZoneOffset.UTC));
        all.add(new ValueFunction("json_object", ValueFunction.Kind.OBJECT, ZoneOffset.UTC));
        all.add(new ValueFunction("json_array", ValueFunction.Kind.ARRAY, ZoneOffset.UTC));
        return all;
    }

    private static boolean text(DataType type) {
        return DataType.Scalar.isText(type);
    }

    /** The type a document of a type is read as: text as it is, any other value cast to {@code JSON}. */
    private static DataType document(DataType type) {
        return text(type) ? type : DataType.JSON;
    }

    /** Reads a path, which fails with the message of DuckDB. */
    private static JsonPath path(Object path) {
        try {
            return path instanceof Long index ? JsonPath.index(index) : JsonPath.parse((String) path);
        } catch (IllegalArgumentException e) {
            throw new ConversionException(e.getMessage());
        }
    }

    /**
     * A function of a JSON text and a path, or a list of paths, or, if the
     * path is optional, of the text alone, with the whole value as the path;
     * an integer path only if the function takes indexes.
     */
    private static final class PathFunction implements ScalarFunction {

        private final String name;
        private final DataType result;
        private final boolean optional;
        private final boolean indexes;
        private final PathBody body;
        /** The read constant path, a {@code JsonPath} or a list of them; {@code null} if it is read per row. */
        private final Object constant;

        PathFunction(String name, DataType result, boolean optional, boolean indexes, PathBody body,
                Object constant) {
            this.name = name;
            this.result = result;
            this.optional = optional;
            this.indexes = indexes;
            this.body = body;
            this.constant = constant;
        }

        PathFunction alias(String alias) {
            return new PathFunction(alias, result, optional, indexes, body, constant);
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public DataType resultType(List<DataType> arguments) {
            if (arguments.isEmpty()) {
                return null;
            }
            if (arguments.size() == 1) {
                return optional ? result : null;
            }
            if (arguments.size() != 2) {
                return null;
            }
            DataType path = arguments.get(1);
            if (path == DataType.VARCHAR || indexes && path.isIntegral() && path != DataType.HUGEINT) {
                return result;
            }
            return path.equals(DataType.listOf(DataType.VARCHAR)) ? DataType.listOf(result) : null;
        }

        @Override
        public List<DataType> coerce(List<DataType> arguments) {
            List<DataType> coerced = new ArrayList<>(arguments);
            coerced.set(0, document(arguments.get(0)));
            if (arguments.size() == 2 && arguments.get(1).isIntegral()) {
                coerced.set(1, DataType.BIGINT);
            }
            return coerced;
        }

        @Override
        public ScalarFunction specialize(List<Expression> arguments) {
            if (arguments.size() != 2 || !(arguments.get(1) instanceof Expression.Literal l) || l.value() == null) {
                return this;
            }
            Object read;
            if (l.value() instanceof List<?> paths) {
                List<JsonPath> list = new ArrayList<>();
                for (Object p : paths) {
                    list.add(p == null ? null : JsonPath.parse((String) p));
                }
                read = list;
            } else {
                Object v = l.value();
                read = v instanceof Number n ? JsonPath.index(n.longValue()) : JsonPath.parse((String) v);
            }
            return new PathFunction(name, result, optional, indexes, body, read);
        }

        @Override
        public Object evaluate(List<DataType> argumentTypes, Object[] arguments) {
            String text = (String) arguments[0];
            if (arguments.length == 1) {
                return body.apply(text, JsonPath.ROOT);
            }
            Object paths = constant != null ? constant : arguments[1];
            if (paths instanceof List<?> list) {
                // A path text of a list read per row is read here.
                JsonText.check(text);
                List<Object> results = new ArrayList<>();
                for (Object p : list) {
                    results.add(p == null ? null : body.apply(text, p instanceof JsonPath jp ? jp : path(p)));
                }
                return results;
            }
            return body.apply(text, paths instanceof JsonPath jp ? jp : path(paths));
        }

        @Override
        public String toString() {
            return name;
        }
    }

    /** {@code json_valid(text)}: whether a text is JSON. */
    private static final SimpleFunction VALID = new SimpleFunction("json_valid",
            types -> types.size() == 1 ? DataType.BOOLEAN : null, types -> List.of(document(types.get(0)))) {
        @Override
        public Object evaluate(List<DataType> types, Object[] args) {
            return JsonText.valid((String) args[0]);
        }
    };

    /** {@code json(text)}: the minimized form of a JSON text. */
    private static final SimpleFunction JSON = new SimpleFunction("json",
            types -> types.size() == 1 ? DataType.JSON : null, types -> List.of(document(types.get(0)))) {
        @Override
        public Object evaluate(List<DataType> types, Object[] args) {
            return JsonText.minify((String) args[0]);
        }
    };

    /**
     * A function that writes values as JSON, as {@link JsonWriter} does
     * with its JSON values minimized: {@code to_json(x)}, of a list only
     * {@code array_to_json} and of a struct only {@code row_to_json}, the
     * object of {@code json_object(key, value, ...)}, whose keys are text, and
     * the array of {@code json_array(...)}, where {@code NULL} is
     * {@code null}.
     */
    private static final class ValueFunction implements ScalarFunction {

        enum Kind { ONE, LIST, STRUCT, OBJECT, ARRAY }

        private final String name;
        private final Kind kind;
        private final ZoneId zone;

        ValueFunction(String name, Kind kind, ZoneId zone) {
            this.name = name;
            this.kind = kind;
            this.zone = zone;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public DataType resultType(List<DataType> arguments) {
            boolean takes = switch (kind) {
                case ONE -> arguments.size() == 1;
                case LIST -> arguments.size() == 1 && arguments.get(0) instanceof DataType.ListType;
                case STRUCT -> arguments.size() == 1 && arguments.get(0) instanceof DataType.Struct;
                case OBJECT -> arguments.size() % 2 == 0 && keys(arguments);
                case ARRAY -> true;
            };
            return takes ? DataType.JSON : null;
        }

        private static boolean keys(List<DataType> arguments) {
            for (int i = 0; i < arguments.size(); i += 2) {
                if (!text(arguments.get(i))) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public boolean nullOnNullInput() {
            return kind == Kind.ONE || kind == Kind.LIST || kind == Kind.STRUCT;
        }

        @Override
        public ScalarFunction inZone(ZoneId newZone) {
            return newZone.equals(zone) ? this : new ValueFunction(name, kind, newZone);
        }

        @Override
        public Object evaluate(List<DataType> argumentTypes, Object[] arguments) {
            if (kind == Kind.ONE || kind == Kind.LIST || kind == Kind.STRUCT) {
                return JsonWriter.write(arguments[0], argumentTypes.get(0), zone, true);
            }
            StringBuilder b = new StringBuilder(kind == Kind.OBJECT ? "{" : "[");
            for (int i = 0; i < arguments.length; i++) {
                if (kind == Kind.OBJECT) {
                    if (arguments[i] == null) {
                        throw new ConversionException("json_object() keys cannot be NULL");
                    }
                    b.append(i > 0 ? "," : "");
                    JsonWriter.quote((String) arguments[i], b);
                    b.append(':');
                    i++;
                } else {
                    b.append(i > 0 ? "," : "");
                }
                String value = JsonWriter.write(arguments[i], argumentTypes.get(i), zone, true);
                b.append(value == null ? "null" : value);
            }
            return b.append(kind == Kind.OBJECT ? '}' : ']').toString();
        }

        @Override
        public String toString() {
            return name;
        }
    }
}
