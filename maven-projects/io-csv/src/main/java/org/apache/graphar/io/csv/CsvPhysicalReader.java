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

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.commons.csv.QuoteMode;
import org.apache.graphar.io.Field;
import org.apache.graphar.io.PhysicalReader;
import org.apache.graphar.io.ReadCapability;
import org.apache.graphar.io.ReadRequest;
import org.apache.graphar.io.ReadResult;
import org.apache.graphar.io.RowBatchCursor;
import org.apache.graphar.io.Schema;
import org.apache.graphar.storage.Storage;
import org.apache.graphar.storage.StorageStreams;

/** UTF-8 CSV with a header, an empty unquoted field for null and a quoted empty string for "". */
public final class CsvPhysicalReader implements PhysicalReader {
    static final CSVFormat FORMAT =
            CSVFormat.RFC4180
                    .builder()
                    .setQuoteMode(QuoteMode.ALL_NON_NULL)
                    .setNullString("")
                    .setRecordSeparator("\n")
                    .get();
    private final Storage storage;

    public CsvPhysicalReader(Storage storage) {
        this.storage = Objects.requireNonNull(storage);
    }

    @Override
    public Set<ReadCapability> capabilities() {
        return Set.of(ReadCapability.LIMIT);
    }

    @Override
    public ReadResult read(ReadRequest request) throws IOException {
        Schema schema =
                request.inputSchema()
                        .orElseThrow(
                                () -> new IllegalArgumentException("CSV requires an input schema"));
        check(schema);
        InputStream stream = StorageStreams.input(storage.inputFile(request.uri()).open());
        try {
            CSVParser parser =
                    FORMAT.builder()
                            .setHeader()
                            .setSkipHeaderRecord(true)
                            .get()
                            .parse(
                                    new InputStreamReader(
                                            stream, StandardCharsets.UTF_8.newDecoder()));
            List<String> names =
                    schema.fields().stream().map(Field::name).collect(Collectors.toList());
            if (!parser.getHeaderNames().equals(names))
                throw new IOException("CSV header disagrees with schema at " + request.uri());
            Iterator<CSVRecord> records = parser.iterator();
            return new RowBatchCursor(request, schema, 0) {
                @Override
                protected Object[] readRow() throws IOException {
                    try {
                        if (!records.hasNext()) return null;
                        CSVRecord record = records.next();
                        if (!record.isConsistent())
                            throw new IOException(
                                    "Invalid CSV width at row " + record.getRecordNumber());
                        Object[] row = new Object[names.size()];
                        for (int i = 0; i < row.length; i++)
                            row[i] = parse(schema.fields().get(i), record.get(i));
                        return row;
                    } catch (UncheckedIOException error) {
                        throw error.getCause();
                    }
                }

                @Override
                protected void release() throws IOException {
                    parser.close();
                }
            }.result(capabilities());
        } catch (IOException | RuntimeException error) {
            try {
                stream.close();
            } catch (IOException secondary) {
                error.addSuppressed(secondary);
            }
            throw error;
        }
    }

    static void check(Schema schema) {
        for (Field field : schema.fields()) {
            switch (field.type().kind()) {
                case BOOLEAN:
                case INT8:
                case INT16:
                case INT32:
                case INT64:
                case FLOAT32:
                case FLOAT64:
                case STRING:
                case DATE:
                case TIMESTAMP_MILLIS:
                    break;
                default:
                    throw new IllegalArgumentException(
                            "Unsupported CSV type: " + field.type().kind());
            }
        }
    }

    private static Object parse(Field field, String value) {
        if (value == null) {
            if (!field.nullable())
                throw new IllegalArgumentException("Missing required value in " + field.name());
            return null;
        }
        switch (field.type().kind()) {
            case STRING:
                return value;
            case BOOLEAN:
                if (value.equalsIgnoreCase("true")) return true;
                if (value.equalsIgnoreCase("false")) return false;
                throw new IllegalArgumentException("Invalid boolean: " + value);
            case INT8:
                return Byte.valueOf(value);
            case INT16:
                return Short.valueOf(value);
            case INT32:
                return Integer.valueOf(value);
            case INT64:
                return Long.valueOf(value);
            case FLOAT32:
                return Float.valueOf(value);
            case FLOAT64:
                return Double.valueOf(value);
            case DATE:
                return LocalDate.parse(value);
            case TIMESTAMP_MILLIS:
                return Instant.parse(value);
            default:
                throw new IllegalArgumentException("Unsupported CSV type: " + field.type().kind());
        }
    }
}
