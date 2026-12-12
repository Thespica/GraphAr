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

package org.apache.graphar.io.orc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.apache.graphar.io.BatchCursor;
import org.apache.graphar.io.ColumnType;
import org.apache.graphar.io.Field;
import org.apache.graphar.io.ReadRequest;
import org.apache.graphar.io.RecordBatch;
import org.apache.graphar.io.RecordBatches;
import org.apache.graphar.io.Schema;
import org.apache.graphar.io.WriteMode;
import org.apache.graphar.io.WriteRequest;
import org.apache.graphar.storage.local.LocalStorage;
import org.apache.hadoop.hive.ql.exec.vector.TimestampColumnVector;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class OrcTimestampTest {
    private static final ColumnType TIMESTAMP = ColumnType.of(ColumnType.Kind.TIMESTAMP_MILLIS);
    private static final Field TIME = new Field("time", TIMESTAMP, false);
    private static final Schema SCHEMA = new Schema(List.of(TIME));

    @Rule public TemporaryFolder dir = new TemporaryFolder();
    private final LocalStorage storage = new LocalStorage();

    @Test
    public void roundTripsBothSidesOfTheEpochAndBothBoundaries() throws Exception {
        List<List<Instant>> expected = new ArrayList<>();
        expected.add(List.of(Instant.ofEpochMilli(-2208988800123L)));
        for (long millis = -5000; millis <= 5000; millis++) {
            if (millis <= -1000 || millis >= 0) expected.add(List.of(Instant.ofEpochMilli(millis)));
        }
        URI uri = write(expected);
        int row = 0;
        try (BatchCursor cursor =
                new OrcPhysicalReader(storage).read(ReadRequest.builder(uri).build()).cursor()) {
            while (cursor.next()) {
                RecordBatch batch = cursor.batch();
                for (int i = 0; i < batch.rowCount(); i++) {
                    assertEquals(expected.get(row++).get(0), batch.column(0).getObject(i));
                }
            }
        }
        assertEquals(expected.size(), row);
    }

    @Test
    public void writerRejectsValuesThatWouldRoundTripOneSecondLate() {
        Instant time = Instant.ofEpochMilli(-1);
        IllegalArgumentException failure =
                assertThrows(IllegalArgumentException.class, () -> write(List.of(List.of(time))));
        assertTrue(failure.getMessage().contains("ORC"));
        assertTrue(failure.getMessage().contains(time.toString()));
        TimestampColumnVector vector = new TimestampColumnVector(1);
        for (long millis = -999; millis < 0; millis++) {
            Instant value = Instant.ofEpochMilli(millis);
            assertThrows(
                    IllegalArgumentException.class, () -> OrcColumns.put(TIME, vector, 0, value));
        }
    }

    @Test
    public void writerRejectsAmbiguousListElements() {
        Field times = new Field("times", ColumnType.listOf(TIMESTAMP), false);
        var vector = OrcColumns.schema(new Schema(List.of(times))).createRowBatch().cols[0];
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        OrcColumns.put(
                                times,
                                vector,
                                0,
                                List.of(Instant.EPOCH, Instant.ofEpochMilli(-500))));
    }

    @Test
    public void readsSignedMillisecondFractionsFromArrow() {
        TimestampColumnVector vector = new TimestampColumnVector(1);
        for (long millis : new long[] {-2208988800123L, -2001, -1999, -1001, -999, -500, -1}) {
            vector.time[0] = millis;
            vector.nanos[0] = (int) (millis % 1000) * 1_000_000;
            assertEquals(Instant.ofEpochMilli(millis), OrcColumns.get(TIMESTAMP, vector, 0));
        }
    }

    @Test
    public void rejectsInconsistentAndSubMillisecondFractions() {
        TimestampColumnVector vector = new TimestampColumnVector(1);
        vector.time[0] = -1;
        for (int fraction : new int[] {-2_000_000, -1_000_001, 999_000_001}) {
            vector.nanos[0] = fraction;
            assertThrows(
                    IllegalArgumentException.class, () -> OrcColumns.get(TIMESTAMP, vector, 0));
        }
    }

    private URI write(List<List<Instant>> rows) throws IOException {
        RecordBatch batch = RecordBatches.ofRows(SCHEMA, rows);
        URI uri = dir.getRoot().toURI().resolve("times.orc");
        try (BatchCursor cursor =
                new BatchCursor() {
                    private boolean ready = true;

                    @Override
                    public boolean next() {
                        if (!ready) return false;
                        ready = false;
                        return true;
                    }

                    @Override
                    public RecordBatch batch() {
                        return batch;
                    }

                    @Override
                    public void close() {}
                }) {
            new OrcPhysicalWriter(storage)
                    .write(new WriteRequest(uri, SCHEMA, WriteMode.CREATE_NEW), cursor);
        }
        return uri;
    }
}
