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

import static org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName.INT32;
import static org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName.INT64;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.apache.graphar.io.BatchCursor;
import org.apache.graphar.io.ColumnRef;
import org.apache.graphar.io.ColumnType;
import org.apache.graphar.io.Filter;
import org.apache.graphar.io.Literal;
import org.apache.graphar.io.Projection;
import org.apache.graphar.io.ReadCapability;
import org.apache.graphar.io.ReadRequest;
import org.apache.graphar.io.ReadResult;
import org.apache.graphar.storage.local.LocalStorage;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.schema.LogicalTypeAnnotation;
import org.apache.parquet.schema.LogicalTypeAnnotation.TimeUnit;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.Types;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ParquetTimestampTest {
    private static final ColumnRef TIME = ColumnRef.of("time");
    private final LocalStorage storage = new LocalStorage();
    private final ParquetPhysicalReader reader = new ParquetPhysicalReader(storage);
    @Rule public TemporaryFolder dir = new TemporaryFolder();

    @Test
    public void decodesExactMillisecondsAndListsOnBothSidesOfTheEpoch() throws Exception {
        for (TimeUnit unit : TimeUnit.values()) {
            long scale = scale(unit);
            URI uri = write(unit, -1001 * scale, -scale, 0L, scale, null);
            try (BatchCursor cursor = reader.read(ReadRequest.builder(uri).build()).cursor()) {
                assertTrue(cursor.next());
                var batch = cursor.batch();
                assertEquals(5, batch.rowCount());
                assertEquals(
                        ColumnType.Kind.TIMESTAMP_MILLIS, batch.column(1).field().type().kind());
                long[] expected = {-1001, -1, 0, 1};
                for (int i = 0; i < expected.length; i++) {
                    Instant value = Instant.ofEpochMilli(expected[i]);
                    assertEquals(value, batch.column(1).getObject(i));
                    assertEquals(Arrays.asList(value, null), batch.column(2).getObject(i));
                }
                assertTrue(batch.column(1).isNull(4));
                assertTrue(batch.column(2).isNull(4));
                assertFalse(cursor.next());
            }
        }
    }

    @Test
    public void scalesStatisticsFiltersForUnprojectedTimestamps() throws Exception {
        for (TimeUnit unit : TimeUnit.values()) {
            for (long sign : new long[] {-1, 1}) {
                long scale = sign * scale(unit);
                URI uri = write(unit, 6 * scale, 8 * scale, 10 * scale);
                // Without scaling, the literal lies outside this row group's physical min/max.
                ReadResult result =
                        filter(uri, Filter.equal(TIME, Literal.of(Instant.ofEpochMilli(sign * 8))));
                assertEquals(List.of(1), ids(result));
                assertTrue(result.report().applied().contains(ReadCapability.FILTER));
            }
        }
    }

    @Test
    public void fallsBackToRowFilteringIfTheLiteralOverflowsThePhysicalUnit() throws Exception {
        for (TimeUnit unit : List.of(TimeUnit.MICROS, TimeUnit.NANOS)) {
            URI uri = write(unit, -scale(unit), null, scale(unit));
            Filter lower =
                    Filter.greaterThan(TIME, Literal.of(Instant.ofEpochMilli(Long.MIN_VALUE)));
            Filter upper = Filter.lessThan(TIME, Literal.of(Instant.ofEpochMilli(Long.MAX_VALUE)));
            ReadResult result = filter(uri, Filter.and(lower, upper));
            assertEquals(List.of(0, 2), ids(result));
            assertTrue(result.report().declined().contains(ReadCapability.FILTER));
        }
    }

    @Test
    public void rejectsLossyConversionsOnlyForColumnsBeingRead() throws Exception {
        for (TimeUnit unit : List.of(TimeUnit.MICROS, TimeUnit.NANOS)) {
            for (long value : new long[] {-1, 1}) {
                URI uri = write(unit, value);
                ReadRequest ids =
                        ReadRequest.builder(uri)
                                .projection(Projection.of(ColumnRef.of("id")))
                                .build();
                assertEquals(List.of(0), ids(reader.read(ids)));
                for (String name : List.of("time", "history")) {
                    ReadRequest request =
                            ReadRequest.builder(uri)
                                    .projection(Projection.of(ColumnRef.of(name)))
                                    .build();
                    try (BatchCursor cursor = reader.read(request).cursor()) {
                        IllegalArgumentException error =
                                assertThrows(IllegalArgumentException.class, cursor::next);
                        assertTrue(error.getMessage().contains("millisecond"));
                    }
                }
            }
        }
    }

    private ReadResult filter(URI uri, Filter filter) throws IOException {
        return reader.read(
                ReadRequest.builder(uri)
                        .projection(Projection.of(ColumnRef.of("id")))
                        .filters(List.of(filter))
                        .build());
    }

    private static List<Integer> ids(ReadResult result) throws IOException {
        List<Integer> ids = new ArrayList<>();
        try (BatchCursor cursor = result.cursor()) {
            while (cursor.next()) {
                for (int row = 0; row < cursor.batch().rowCount(); row++) {
                    ids.add((Integer) cursor.batch().column(0).getObject(row));
                }
            }
        }
        return ids;
    }

    private static long scale(TimeUnit unit) {
        return unit == TimeUnit.MILLIS ? 1 : unit == TimeUnit.MICROS ? 1000 : 1_000_000;
    }

    private URI write(TimeUnit unit, Long... values) throws IOException {
        URI uri = dir.newFolder().toURI().resolve("timestamps.parquet");
        MessageType schema =
                new MessageType(
                        "external",
                        Types.required(INT32).named("id"),
                        Types.optional(INT64)
                                .as(LogicalTypeAnnotation.timestampType(false, unit))
                                .named("time"),
                        Types.optionalList()
                                .element(
                                        Types.optional(INT64)
                                                .as(LogicalTypeAnnotation.timestampType(true, unit))
                                                .named("element"))
                                .named("history"));
        SimpleGroupFactory factory = new SimpleGroupFactory(schema);
        try (ParquetWriter<Group> writer =
                ExampleParquetWriter.builder(new ParquetOutputFile(storage.outputFile(uri)))
                        .withType(schema)
                        .build()) {
            for (int index = 0; index < values.length; index++) {
                Long value = values[index];
                Group row = factory.newGroup().append("id", index);
                if (value != null) {
                    row.add("time", value);
                    Group list = row.addGroup("history");
                    list.addGroup("list").add("element", value);
                    list.addGroup("list");
                }
                writer.write(row);
            }
        }
        return uri;
    }
}
