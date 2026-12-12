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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.Test;

public class RowFilterTest {
    private final ColumnRef id = ColumnRef.of("id");
    private final ColumnRef name = ColumnRef.of("name");
    private final Schema schema =
            new Schema(
                    List.of(
                            new Field("id", ColumnType.of(ColumnType.Kind.INT64), true),
                            new Field("name", ColumnType.of(ColumnType.Kind.STRING), true)));

    @Test
    public void nullComparisonAndNegationDiffer() {
        Object[] missing = {null, "abc"};
        assertFalse(
                RowFilter.bind(schema, List.of(Filter.notEqual(id, Literal.of(1L)))).test(missing));
        assertTrue(
                RowFilter.bind(schema, List.of(Filter.not(Filter.equal(id, Literal.of(1L)))))
                        .test(missing));
    }

    @Test
    public void validatesAllBranchesBeforeAnyRowsAreReturned() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        RowFilter.bind(
                                schema,
                                List.of(
                                        Filter.or(
                                                Filter.isNull(id),
                                                Filter.equal(id, Literal.of(1))))));
        assertThrows(
                IllegalArgumentException.class,
                () -> RowFilter.bind(schema, List.of(Filter.isNull(ColumnRef.of("absent")))));
    }

    @Test
    public void combinesNestedFiltersAndResolvesAllInputs() {
        List<Filter> terms =
                List.of(
                        Filter.isNotNull(id),
                        Filter.or(
                                Filter.lessThan(id, Literal.of(2L)),
                                Filter.and(
                                        Filter.isNotNull(name),
                                        Filter.greaterThanOrEqual(name, Literal.of("abc")))));
        Predicate<Object[]> test = RowFilter.bind(schema, terms);
        assertEquals(Set.of("name", "id"), RowFilter.columns(terms));
        assertTrue(test.test(new Object[] {1L, null}));
        assertFalse(test.test(new Object[] {2L, null}));
        assertFalse(test.test(new Object[] {null, "xyz"}));
        assertTrue(test.test(new Object[] {3L, "abc"}));
    }
}
