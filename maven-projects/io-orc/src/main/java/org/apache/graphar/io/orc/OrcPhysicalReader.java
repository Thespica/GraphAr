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

import java.io.IOException;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import org.apache.graphar.io.ColumnRef;
import org.apache.graphar.io.PhysicalReader;
import org.apache.graphar.io.ReadCapability;
import org.apache.graphar.io.ReadRequest;
import org.apache.graphar.io.ReadResult;
import org.apache.graphar.io.RowBatchCursor;
import org.apache.graphar.io.RowFilter;
import org.apache.graphar.io.RowRange;
import org.apache.graphar.io.Schema;
import org.apache.graphar.storage.Storage;
import org.apache.hadoop.hive.ql.exec.vector.VectorizedRowBatch;
import org.apache.orc.OrcFile;
import org.apache.orc.Reader;
import org.apache.orc.RecordReader;
import org.apache.orc.TypeDescription;

/** Projects selected ORC columns and seeks directly to the start of a requested row range. */
public final class OrcPhysicalReader implements PhysicalReader {
    private final Storage storage;

    public OrcPhysicalReader(Storage storage) {
        this.storage = Objects.requireNonNull(storage);
    }

    @Override
    public Set<ReadCapability> capabilities() {
        return Set.of(ReadCapability.PROJECTION, ReadCapability.ROW_RANGE, ReadCapability.LIMIT);
    }

    @Override
    public ReadResult read(ReadRequest request) throws IOException {
        OrcStorage fs = new OrcStorage(storage, request.uri());
        Reader reader =
                OrcFile.createReader(
                        OrcStorage.CHUNK,
                        OrcFile.readerOptions(fs.getConf()).filesystem(fs).useUTCTimestamp(true));
        try {
            TypeDescription type = reader.getSchema();
            Schema schema = OrcColumns.schema(type);
            long start =
                    Math.min(
                            request.rowRange().map(RowRange::startInclusive).orElse(0L),
                            reader.getNumberOfRows());
            return new Cursor(request, reader, schema, start).result(capabilities());
        } catch (IOException | RuntimeException error) {
            try {
                reader.close();
            } catch (IOException secondary) {
                error.addSuppressed(secondary);
            }
            throw error;
        }
    }

    private static final class Cursor extends RowBatchCursor {
        private final Reader reader;
        private final Schema schema;
        private final RecordReader rows;
        private final VectorizedRowBatch batch;
        private final boolean[] needed;
        private int index;
        private final boolean empty;

        Cursor(ReadRequest request, Reader reader, Schema schema, long start) throws IOException {
            super(request, schema, start);
            this.reader = reader;
            this.schema = schema;
            TypeDescription type = reader.getSchema();
            this.needed = new boolean[schema.fields().size()];
            if (request.projection().isAllColumns()) Arrays.fill(needed, true);
            for (ColumnRef ref : request.projection().columns()) needed[schema.resolve(ref)] = true;
            for (String name : RowFilter.columns(request.filters()))
                needed[schema.resolve(ColumnRef.of(name))] = true;
            boolean[] include = new boolean[type.getMaximumId() + 1];
            include[0] = true;
            for (int i = 0; i < needed.length; i++) {
                if (!needed[i]) continue;
                TypeDescription field = type.getChildren().get(i);
                Arrays.fill(include, field.getId(), field.getMaximumId() + 1, true);
            }
            batch = type.createRowBatch();
            rows = reader.rows(reader.options().include(include));
            empty = start >= reader.getNumberOfRows();
            try {
                if (!empty && start > 0) rows.seekToRow(start);
            } catch (IOException | RuntimeException error) {
                try {
                    rows.close();
                } catch (IOException secondary) {
                    error.addSuppressed(secondary);
                }
                throw error;
            }
        }

        @Override
        protected Object[] readRow() throws IOException {
            if (empty) return null;
            if (index >= batch.size) {
                if (!rows.nextBatch(batch)) return null;
                index = 0;
            }
            Object[] row = new Object[needed.length];
            int rowId = batch.selectedInUse ? batch.selected[index] : index;
            for (int i = 0; i < needed.length; i++) {
                if (needed[i])
                    row[i] = OrcColumns.get(schema.fields().get(i).type(), batch.cols[i], rowId);
            }
            index++;
            return row;
        }

        @Override
        protected void release() throws IOException {
            try (Reader file = reader) {
                rows.close();
            }
        }
    }
}
