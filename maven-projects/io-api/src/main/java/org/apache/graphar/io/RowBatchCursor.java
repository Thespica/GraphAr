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

import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.IntStream;

/**
 * Shared row-to-batch adapter for backends that decode a physical row at a time. Applies the source
 * range before filtering and the limit afterwards. Subclasses may skip unneeded columns.
 */
public abstract class RowBatchCursor implements BatchCursor {
    private final ReadRequest request;
    private final Schema output;
    private final int[] columns;
    private final Predicate<Object[]> matches;
    private final long begin;
    private final long end;
    private long position;
    private long remaining;
    private RecordBatch current;
    private boolean closed;

    protected RowBatchCursor(ReadRequest request, Schema schema, long position) {
        this.request = request;
        this.position = position;
        this.begin = request.rowRange().map(RowRange::startInclusive).orElse(0L);
        this.end = request.rowRange().map(RowRange::endExclusive).orElse(Long.MAX_VALUE);
        this.remaining = request.limit().orElse(Long.MAX_VALUE);
        this.matches = RowFilter.bind(schema, request.filters());
        this.columns =
                request.projection().isAllColumns()
                        ? IntStream.range(0, schema.fields().size()).toArray()
                        : request.projection().columns().stream()
                                .mapToInt(schema::resolve)
                                .toArray();
        List<Field> fields = new ArrayList<>();
        for (int index : columns) fields.add(schema.fields().get(index));
        this.output = new Schema(fields);
    }

    /** Accounts for every requested hint, including those handled here by fallback. */
    public final ReadResult result(Set<ReadCapability> capabilities) {
        Set<ReadCapability> applied = EnumSet.noneOf(ReadCapability.class);
        applied.addAll(request.requestedCapabilities());
        applied.retainAll(capabilities);
        Set<ReadCapability> declined = EnumSet.noneOf(ReadCapability.class);
        declined.addAll(request.requestedCapabilities());
        declined.removeAll(applied);
        return new ReadResult(request, this, new ReadReport(applied, declined));
    }

    /** Returns physical values in schema order or null at end of file. */
    protected abstract Object[] readRow() throws IOException;

    protected abstract void release() throws IOException;

    @Override
    public final boolean next() throws IOException {
        current = null;
        if (closed) return false;
        try {
            List<List<?>> rows = new ArrayList<>();
            while (position < end && remaining > 0 && rows.size() < 1024) {
                Object[] row = readRow();
                if (row == null) break;
                if (position++ < begin || !matches.test(row)) continue;
                List<Object> projected = new ArrayList<>(columns.length);
                for (int index : columns) projected.add(row[index]);
                rows.add(projected);
                remaining--;
            }
            if (rows.isEmpty()) {
                close();
                return false;
            }
            current = RecordBatches.ofRows(output, rows);
            return true;
        } catch (IOException | RuntimeException error) {
            try {
                close();
            } catch (IOException secondary) {
                error.addSuppressed(secondary);
            }
            throw error;
        }
    }

    @Override
    public final RecordBatch batch() {
        if (current == null) throw new IllegalStateException("No current batch");
        return current;
    }

    @Override
    public final void close() throws IOException {
        if (!closed) {
            closed = true;
            current = null;
            release();
        }
    }
}
