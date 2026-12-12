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

package org.apache.graphar.io.parquet;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.apache.graphar.io.ComparisonOperator;
import org.apache.graphar.io.Filter;
import org.apache.graphar.io.Literal;
import org.apache.parquet.filter2.predicate.FilterApi;
import org.apache.parquet.filter2.predicate.FilterPredicate;
import org.apache.parquet.filter2.predicate.Operators;
import org.apache.parquet.io.api.Binary;
import org.apache.parquet.schema.MessageType;

/**
 * Translates predicates safe for statistics pruning. Every retained row still goes through the
 * exact Java comparison. No negation is pushed because nulls use two-valued logic.
 */
final class ParquetPredicates implements Filter.Visitor<FilterPredicate> {
    private final MessageType schema;

    private ParquetPredicates(MessageType schema) {
        this.schema = schema;
    }

    static FilterPredicate compile(List<Filter> filters, MessageType schema) {
        return filters.isEmpty() ? null : new ParquetPredicates(schema).combine(filters, true);
    }

    @Override
    public FilterPredicate comparison(Filter.Comparison filter) {
        String name = filter.column().name();
        // FilterApi treats a dot as a nested path separator.
        if (name.contains(".")) return null;
        Object v = filter.value().map(Literal::value).orElse(null);
        ComparisonOperator op = filter.operator();
        if (v instanceof Long) return compare(FilterApi.longColumn(name), (Long) v, op);
        if (v instanceof Integer || v instanceof Short || v instanceof Byte)
            return compare(FilterApi.intColumn(name), ((Number) v).intValue(), op);
        if (v instanceof LocalDate) {
            long days = ((LocalDate) v).toEpochDay();
            if (days < Integer.MIN_VALUE || days > Integer.MAX_VALUE) return null;
            return compare(FilterApi.intColumn(name), (int) days, op);
        }
        if (v instanceof Instant) {
            try {
                int scale = ParquetColumn.timestampUnitsPerMillisecond(schema.getType(name));
                long raw = Math.multiplyExact(((Instant) v).toEpochMilli(), scale);
                return compare(FilterApi.longColumn(name), raw, op);
            } catch (ArithmeticException outsidePhysicalRange) {
                // Keep the exact row-level comparison when the literal cannot fit in INT64.
                return null;
            }
        }
        if (v instanceof Boolean && op == ComparisonOperator.EQUAL)
            return FilterApi.eq(FilterApi.booleanColumn(name), (Boolean) v);
        // UTF-8 byte order and Java UTF-16 order disagree for some Unicode strings.
        if (v instanceof String && op == ComparisonOperator.EQUAL)
            return FilterApi.eq(FilterApi.binaryColumn(name), Binary.fromString((String) v));
        return null;
    }

    private static <
                    T extends Comparable<T>,
                    C extends
                            Operators.Column<T> & Operators.SupportsEqNotEq
                                    & Operators.SupportsLtGt>
            FilterPredicate compare(C column, T value, ComparisonOperator op) {
        switch (op) {
            case EQUAL:
                return FilterApi.eq(column, value);
            case NOT_EQUAL:
                return FilterApi.notEq(column, value);
            case LESS_THAN:
                return FilterApi.lt(column, value);
            case LESS_THAN_OR_EQUAL:
                return FilterApi.ltEq(column, value);
            case GREATER_THAN:
                return FilterApi.gt(column, value);
            case GREATER_THAN_OR_EQUAL:
                return FilterApi.gtEq(column, value);
            default:
                return null;
        }
    }

    private FilterPredicate combine(List<Filter> filters, boolean all) {
        FilterPredicate result = null;
        for (Filter term : filters) {
            FilterPredicate child = term.accept(this);
            if (child == null) return null;
            if (result == null) result = child;
            else result = all ? FilterApi.and(result, child) : FilterApi.or(result, child);
        }
        return result;
    }

    @Override
    public FilterPredicate and(Filter.And filter) {
        return combine(filter.operands(), true);
    }

    @Override
    public FilterPredicate or(Filter.Or filter) {
        return combine(filter.operands(), false);
    }

    @Override
    public FilterPredicate not(Filter.Not filter) {
        return null;
    }
}
