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

package org.apache.graphar.io.csv;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import org.apache.commons.csv.CSVPrinter;
import org.apache.graphar.io.BatchCursor;
import org.apache.graphar.io.Field;
import org.apache.graphar.io.PhysicalWriter;
import org.apache.graphar.io.RecordBatch;
import org.apache.graphar.io.WriteMode;
import org.apache.graphar.io.WriteRequest;
import org.apache.graphar.storage.OutputFile;
import org.apache.graphar.storage.Storage;
import org.apache.graphar.storage.StorageStreams;

/** Writes GraphAr scalar columns in schema order with a UTF-8 CSV header. */
public final class CsvPhysicalWriter implements PhysicalWriter {
    private final Storage storage;

    public CsvPhysicalWriter(Storage storage) {
        this.storage = Objects.requireNonNull(storage);
    }

    @Override
    public Optional<String> formatName() {
        return Optional.of("csv");
    }

    @Override
    public void write(WriteRequest request, BatchCursor batches) throws IOException {
        if (request.mode() == WriteMode.APPEND)
            throw new UnsupportedOperationException("CSV append is unsupported");
        CsvPhysicalReader.check(request.schema());
        OutputFile file = storage.outputFile(request.uri());
        try (BufferedWriter out =
                        new BufferedWriter(
                                new OutputStreamWriter(
                                        StorageStreams.output(
                                                request.mode() == WriteMode.CREATE_NEW
                                                        ? file.create()
                                                        : file.createOrOverwrite()),
                                        StandardCharsets.UTF_8));
                CSVPrinter printer = new CSVPrinter(out, CsvPhysicalReader.FORMAT)) {
            for (Field field : request.schema().fields()) printer.print(field.name());
            printer.println();
            while (batches.next()) {
                RecordBatch batch = batches.batch();
                if (!request.schema().equals(batch.schema()))
                    throw new IllegalArgumentException("CSV batch schema mismatch");
                for (int row = 0; row < batch.rowCount(); row++) {
                    for (int column = 0; column < batch.columnCount(); column++) {
                        Object value = batch.column(column).getObject(row);
                        if (value == null && !batch.schema().fields().get(column).nullable())
                            throw new IllegalArgumentException("Required field is null");
                        if (value instanceof Instant
                                && ((Instant) value).getNano() % 1_000_000 != 0)
                            throw new IllegalArgumentException(
                                    "Expected millisecond CSV timestamp");
                        printer.print(value);
                    }
                    printer.println();
                }
            }
        }
    }
}
