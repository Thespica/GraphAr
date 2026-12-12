/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.graphar.io;

import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/** Binds a read request's predicates once, before a backend starts returning rows. */
public final class RowFilter {
    private RowFilter() {}

    /** Includes columns used only for filtering, independent of the output projection. */
    public static Set<String> columns(List<Filter> filters) {
        Set<String> names = new HashSet<>();
        for (Filter filter : filters) collect(filter, names);
        return Set.copyOf(names);
    }

    private static void collect(Filter filter, Set<String> names) {
        if (filter instanceof Filter.Comparison) {
            names.add(((Filter.Comparison) filter).column().name());
        } else if (filter instanceof Filter.Not) {
            collect(((Filter.Not) filter).operand(), names);
        } else {
            for (Filter child : ((Filter.Junction) filter).operands()) collect(child, names);
        }
    }

    /** Compiles the conjunction into a predicate over boxed values in the supplied schema order. */
    public static Predicate<Object[]> bind(Schema schema, List<Filter> filters) {
        return new Binder(schema).combine(filters, true);
    }

    private static final class Binder implements Filter.Visitor<Predicate<Object[]>> {
        private final Schema schema;

        Binder(Schema schema) {
            this.schema = schema;
        }

        @Override
        public Predicate<Object[]> comparison(Filter.Comparison filter) {
            int index = schema.resolve(filter.column());
            ColumnType.Kind type = schema.fields().get(index).type().kind();
            if (filter.operator() == ComparisonOperator.IS_NULL) return row -> row[index] == null;
            if (filter.operator() == ComparisonOperator.IS_NOT_NULL)
                return row -> row[index] != null;
            Object literal = filter.value().orElseThrow().value();
            switch (type) {
                case BOOLEAN:
                    return typed(index, filter, Boolean.class, literal);
                case INT8:
                    return typed(index, filter, Byte.class, literal);
                case INT16:
                    return typed(index, filter, Short.class, literal);
                case INT32:
                    return typed(index, filter, Integer.class, literal);
                case INT64:
                    return typed(index, filter, Long.class, literal);
                case FLOAT32:
                    return typed(index, filter, Float.class, literal);
                case FLOAT64:
                    return typed(index, filter, Double.class, literal);
                case STRING:
                    return typed(index, filter, String.class, literal);
                case DATE:
                    return typed(index, filter, LocalDate.class, literal);
                case TIMESTAMP_MILLIS:
                    return typed(index, filter, Instant.class, literal);
                default:
                    throw new IllegalArgumentException(
                            "Cannot compare " + type + " column " + filter.column());
            }
        }

        private <T extends Comparable<? super T>> Predicate<Object[]> typed(
                int index, Filter.Comparison filter, Class<T> type, Object literal) {
            if (!type.isInstance(literal))
                throw new IllegalArgumentException(
                        "Filter on " + filter.column() + " requires " + type.getSimpleName());
            T expected = type.cast(literal);
            return row -> {
                if (row[index] == null) return false;
                int comparison = type.cast(row[index]).compareTo(expected);
                switch (filter.operator()) {
                    case EQUAL:
                        return comparison == 0;
                    case NOT_EQUAL:
                        return comparison != 0;
                    case LESS_THAN:
                        return comparison < 0;
                    case LESS_THAN_OR_EQUAL:
                        return comparison <= 0;
                    case GREATER_THAN:
                        return comparison > 0;
                    case GREATER_THAN_OR_EQUAL:
                        return comparison >= 0;
                    default:
                        throw new IllegalStateException("Unexpected comparison");
                }
            };
        }

        private Predicate<Object[]> combine(List<Filter> filters, boolean all) {
            Predicate<Object[]> result = row -> all;
            for (Filter filter : filters) {
                Predicate<Object[]> operand = filter.accept(this);
                result = all ? result.and(operand) : result.or(operand);
            }
            return result;
        }

        @Override
        public Predicate<Object[]> and(Filter.And filter) {
            return combine(filter.operands(), true);
        }

        @Override
        public Predicate<Object[]> or(Filter.Or filter) {
            return combine(filter.operands(), false);
        }

        @Override
        public Predicate<Object[]> not(Filter.Not filter) {
            return filter.operand().accept(this).negate();
        }
    }
}
