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

package org.apache.graphar.reader;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.apache.graphar.io.BatchCursor;
import org.apache.graphar.io.ColumnRef;
import org.apache.graphar.io.PhysicalReader;
import org.apache.graphar.io.Projection;
import org.apache.graphar.io.ReadReport;
import org.apache.graphar.io.ReadRequest;
import org.apache.graphar.io.ReadResult;
import org.apache.graphar.io.RecordBatch;
import org.apache.graphar.io.RowRange;
import org.apache.graphar.io.Schema;

/**
 * The same row range of several GraphAr chunks that GraphAr aligns by row position, such as a
 * topology chunk and its edge property chunks. The chunks are consumed in lockstep and must hold
 * exactly the rows of the range.
 */
final class AlignedRows implements Closeable {
    private final List<URI> uris;
    private final List<Stream> streams;
    private final long expectedRows;
    private long rows;

    private AlignedRows(List<URI> uris, List<Stream> streams, long expectedRows) {
        this.uris = uris;
        this.streams = streams;
        this.expectedRows = expectedRows;
    }

    static ReadRequest request(URI path, Schema schema, List<String> columns, RowRange range) {
        return ReadRequest.builder(path)
                .inputSchema(schema)
                .projection(
                        Projection.of(
                                columns.stream().map(ColumnRef::of).collect(Collectors.toList())))
                .rowRange(range)
                .build();
    }

    /** Opens the selected groups together. If one fails, close every earlier cursor. */
    static AlignedRows open(
            PhysicalReader reader, List<ReadRequest> requests, Consumer<ReadReport> report)
            throws IOException {
        List<Stream> streams = new ArrayList<>(requests.size());
        List<URI> uris = new ArrayList<>(requests.size());
        RowRange range = requests.get(0).rowRange().orElseThrow();
        try {
            for (ReadRequest request : requests) {
                uris.add(request.uri());
                ReadResult result = reader.read(request);
                streams.add(new Stream(result.cursor(), request));
                report.accept(result.report());
            }
        } catch (IOException | RuntimeException failure) {
            closeAll(streams, failure);
            throw failure;
        }
        return new AlignedRows(
                List.copyOf(uris), streams, range.endExclusive() - range.startInclusive());
    }

    /** Advances every chunk by one row, failing if they disagree on where the range ends. */
    boolean next() throws IOException {
        boolean advanced = streams.get(0).next();
        for (int index = 1; index < streams.size(); index++) {
            if (streams.get(index).next() != advanced) {
                throw new IllegalArgumentException(
                        "GraphAr chunk "
                                + uris.get(index)
                                + " is not row-aligned with "
                                + uris.get(0));
            }
        }
        if (advanced ? ++rows > expectedRows : rows != expectedRows) {
            throw new IllegalArgumentException(
                    "GraphAr chunk "
                            + uris.get(0)
                            + " returned a different row count than its range: expected "
                            + expectedRows);
        }
        return advanced;
    }

    /** Returns a value of the current row from one chunk's projected columns. */
    Object value(int chunk, int column) {
        return streams.get(chunk).value(column);
    }

    @Override
    public void close() throws IOException {
        IOException failure = closeAll(streams, null);
        if (failure != null) {
            throw failure;
        }
    }

    private static IOException closeAll(List<Stream> streams, Exception primary) {
        IOException failure = null;
        for (Stream stream : streams) {
            try {
                stream.cursor.close();
            } catch (IOException exception) {
                if (primary != null) {
                    primary.addSuppressed(exception);
                } else if (failure == null) {
                    failure = exception;
                } else {
                    failure.addSuppressed(exception);
                }
            }
        }
        return failure;
    }

    private static final class Stream {
        private final BatchCursor cursor;
        private RecordBatch batch;
        private int row;

        private final ReadRequest request;

        private Stream(BatchCursor cursor, ReadRequest request) {
            this.request = request;
            this.cursor = cursor;
        }

        private boolean next() throws IOException {
            while (batch == null || row + 1 >= batch.rowCount()) {
                if (!cursor.next()) {
                    batch = null;
                    return false;
                }
                batch = cursor.batch();
                if (batch.columnCount() != request.projection().columns().size()) {
                    throw new IllegalArgumentException("Wrong projected width at " + request.uri());
                }
                for (int i = 0; i < batch.columnCount(); i++) {
                    if (!request.projection()
                            .columns()
                            .get(i)
                            .name()
                            .equals(batch.schema().fields().get(i).name())) {
                        throw new IllegalArgumentException(
                                "Wrong projected column order at " + request.uri());
                    }
                }
                row = -1;
            }
            row++;
            return true;
        }

        private Object value(int column) {
            return batch.column(column).getObject(row);
        }
    }
}
