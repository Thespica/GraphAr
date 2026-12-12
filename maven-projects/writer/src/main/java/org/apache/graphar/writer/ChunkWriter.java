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

package org.apache.graphar.writer;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.LongFunction;
import org.apache.graphar.info.Property;
import org.apache.graphar.info.PropertyGroup;
import org.apache.graphar.info.type.Cardinality;
import org.apache.graphar.info.type.DataType;
import org.apache.graphar.io.BatchCursor;
import org.apache.graphar.io.ColumnType;
import org.apache.graphar.io.Field;
import org.apache.graphar.io.PhysicalWriter;
import org.apache.graphar.io.RecordBatch;
import org.apache.graphar.io.RecordBatches;
import org.apache.graphar.io.Schema;
import org.apache.graphar.io.WriteMode;
import org.apache.graphar.io.WriteRequest;
import org.apache.graphar.util.GeneralParams;

/** Converts the GraphAr v1 columns into bounded, format-independent batches. */
final class ChunkWriter {
    private static final int BATCH_SIZE = 4096;
    private final URI root;
    private final PhysicalWriter writer;
    private long chunks;

    ChunkWriter(URI root, PhysicalWriter writer) {
        this.root = root;
        this.writer = writer;
    }

    long chunks() {
        return chunks;
    }

    private static Field id(String name) {
        return new Field(name, ColumnType.of(ColumnType.Kind.INT64), false);
    }

    static ColumnType type(DataType type) {
        if (type.isList()) return ColumnType.listOf(type(type.getValueType()));
        if (type == DataType.BOOL) return ColumnType.of(ColumnType.Kind.BOOLEAN);
        if (type == DataType.INT32) return ColumnType.of(ColumnType.Kind.INT32);
        if (type == DataType.INT64) return ColumnType.of(ColumnType.Kind.INT64);
        if (type == DataType.FLOAT) return ColumnType.of(ColumnType.Kind.FLOAT32);
        if (type == DataType.DOUBLE) return ColumnType.of(ColumnType.Kind.FLOAT64);
        if (type == DataType.STRING) return ColumnType.of(ColumnType.Kind.STRING);
        if (type == DataType.DATE) return ColumnType.of(ColumnType.Kind.DATE);
        if (type == DataType.TIMESTAMP) return ColumnType.of(ColumnType.Kind.TIMESTAMP_MILLIS);
        throw new IllegalArgumentException("Unknown GraphAr type " + type);
    }

    void vertices(URI uri, PropertyGroup group, long start, List<Map<String, ?>> rows)
            throws IOException {
        properties(uri, group, start, rows.size(), i -> rows.get((int) i));
    }

    void edges(URI uri, PropertyGroup group, List<EdgeRecord> rows) throws IOException {
        properties(uri, group, -1, rows.size(), i -> rows.get((int) i).properties());
    }

    private void properties(
            URI uri,
            PropertyGroup group,
            long start,
            int count,
            LongFunction<Map<String, ?>> values)
            throws IOException {
        List<Field> fields = new ArrayList<>();
        if (start >= 0) fields.add(id(GeneralParams.vertexIndexCol));
        for (Property property : group) {
            ColumnType type = type(property.getDataType());
            if (property.getCardinality() != Cardinality.SINGLE) type = ColumnType.listOf(type);
            fields.add(new Field(property.getName(), type, property.isNullable()));
        }
        write(
                uri,
                new Schema(fields),
                count,
                i -> {
                    List<Object> row = new ArrayList<>(fields.size());
                    if (start >= 0) row.add(start + i);
                    Map<String, ?> data = values.apply(i);
                    for (Property property : group) {
                        Object value = data.get(property.getName());
                        if (property.getCardinality() == Cardinality.SET
                                && value instanceof List<?>) {
                            List<?> list = (List<?>) value;
                            if (new HashSet<>(list).size() != list.size())
                                throw new IllegalArgumentException(
                                        "Duplicate value for set property " + property.getName());
                        }
                        row.add(value);
                    }
                    return row;
                });
    }

    void topology(URI uri, List<EdgeRecord> edges) throws IOException {
        Schema schema =
                new Schema(List.of(id(GeneralParams.srcIndexCol), id(GeneralParams.dstIndexCol)));
        write(
                uri,
                schema,
                edges.size(),
                i -> {
                    EdgeRecord edge = edges.get((int) i);
                    return List.of(edge.source(), edge.destination());
                });
    }

    void offsets(URI uri, long[] offsets) throws IOException {
        write(
                uri,
                new Schema(List.of(id(GeneralParams.offsetCol))),
                offsets.length,
                i -> List.of(offsets[(int) i]));
    }

    private void write(URI path, Schema schema, int count, LongFunction<List<?>> row)
            throws IOException {
        WriteRequest request = new WriteRequest(root.resolve(path), schema, WriteMode.CREATE_NEW);
        try (BatchCursor cursor =
                new BatchCursor() {
                    private int index;
                    private RecordBatch batch;

                    @Override
                    public boolean next() {
                        if (index >= count) {
                            batch = null;
                            return false;
                        }
                        int length = Math.min(BATCH_SIZE, count - index);
                        List<List<?>> rows = new ArrayList<>(length);
                        for (int i = 0; i < length; i++) rows.add(row.apply(index++));
                        batch = RecordBatches.ofRows(schema, rows);
                        return true;
                    }

                    @Override
                    public RecordBatch batch() {
                        if (batch == null) throw new IllegalStateException("No current batch");
                        return batch;
                    }

                    @Override
                    public void close() {
                        index = count;
                        batch = null;
                    }
                }) {
            writer.write(request, cursor);
        }
        chunks++;
    }
}
