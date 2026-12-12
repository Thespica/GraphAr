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

package org.apache.graphar.validator;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.apache.graphar.core.ChunkMath;
import org.apache.graphar.core.EdgeRange;
import org.apache.graphar.core.OffsetChunk;
import org.apache.graphar.info.EdgeInfo;
import org.apache.graphar.info.GraphInfo;
import org.apache.graphar.info.PropertyGroup;
import org.apache.graphar.info.VertexInfo;
import org.apache.graphar.info.loader.GraphInfoLoader;
import org.apache.graphar.info.type.AdjListType;
import org.apache.graphar.io.BatchCursor;
import org.apache.graphar.io.ColumnRef;
import org.apache.graphar.io.ColumnType;
import org.apache.graphar.io.Field;
import org.apache.graphar.io.PhysicalReader;
import org.apache.graphar.io.Projection;
import org.apache.graphar.io.ReadRequest;
import org.apache.graphar.io.RecordBatch;
import org.apache.graphar.io.Schema;
import org.apache.graphar.layout.ChunkSchemas;
import org.apache.graphar.layout.ControlFiles;
import org.apache.graphar.layout.StorageGraphInfoLoader;
import org.apache.graphar.storage.Storage;
import org.apache.graphar.validator.ValidationIssue.Code;

/**
 * Checks metadata, counts, payload alignment and topology without changing the dataset. Reads every
 * declared layout via the supplied physical reader. Independent chunks continue to be checked after
 * a failure, up to the configured issue limit.
 */
public final class DatasetValidator {
    private final Storage storage;
    private final PhysicalReader reader;
    private final int maxIssues;

    public DatasetValidator(Storage storage, PhysicalReader reader) {
        this(storage, reader, 100);
    }

    public DatasetValidator(Storage storage, PhysicalReader reader, int maxIssues) {
        this.storage = Objects.requireNonNull(storage);
        this.reader = Objects.requireNonNull(reader);
        if (maxIssues < 1) throw new IllegalArgumentException("Issue limit must be positive");
        this.maxIssues = maxIssues;
    }

    /**
     * Loads metadata and payloads with the configured storage.
     *
     * @param uri graph YAML URI
     * @return located issues, up to the configured limit
     */
    public ValidationReport validate(URI uri) {
        return validate(uri, new StorageGraphInfoLoader(storage));
    }

    /**
     * Loads the graph and reports missing or malformed metadata at its entry point.
     *
     * @param graphUri graph YAML URI
     * @param loader metadata loader used for this graph
     * @return located issues, up to the configured limit
     */
    public ValidationReport validate(URI graphUri, GraphInfoLoader loader) {
        Objects.requireNonNull(graphUri);
        Objects.requireNonNull(loader);
        GraphInfo graph;
        try {
            graph = loader.loadGraphInfo(graphUri);
        } catch (IOException | RuntimeException error) {
            return new ValidationReport(
                    List.of(new ValidationIssue(Code.METADATA, graphUri, describe(error))), false);
        }
        return validate(graph, graph.getBaseUri());
    }

    /**
     * Validates an already loaded schema against a specified dataset directory.
     *
     * @param graph previously loaded graph metadata
     * @param directory dataset directory for relative paths
     * @return located issues, up to the configured limit
     */
    public ValidationReport validate(GraphInfo graph, URI directory) {
        Objects.requireNonNull(graph);
        Objects.requireNonNull(directory);
        URI root = directory.toString().endsWith("/") ? directory : URI.create(directory + "/");
        Pass pass = new Pass(root);
        try {
            pass.check(graph);
        } catch (IllegalArgumentException | ArithmeticException error) {
            pass.issue(Code.METADATA, root, describe(error));
        }
        return new ValidationReport(pass.issues, pass.full());
    }

    private static String describe(Exception e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    private final class Pass {
        private final URI root;
        private final List<ValidationIssue> issues = new ArrayList<>();
        private final Map<String, Long> counts = new HashMap<>();

        Pass(URI root) {
            this.root = root;
        }

        boolean full() {
            return issues.size() >= maxIssues;
        }

        void issue(Code code, URI uri, String message) {
            if (!full()) issues.add(new ValidationIssue(code, root.resolve(uri), message));
        }

        void check(GraphInfo graph) {
            if (!graph.isValidated()) {
                issue(Code.METADATA, root, "Invalid graph metadata");
                return;
            }
            for (VertexInfo vertex : graph.getVertexInfos()) {
                if (full()) return;
                Long n = count(vertex.getVerticesNumFileUri());
                if (n == null) continue;
                counts.put(vertex.getType(), n);
                long size = vertex.getChunkSize();
                long length = ChunkMath.chunkCount(n, size);
                if (!vertex.getLabels().isEmpty()) {
                    Schema labels = ChunkSchemas.labels(vertex);
                    for (long i = 0; i < length && !full(); i++) {
                        scan(
                                vertex.getLabelChunkUri(i),
                                Math.min(n - i * size, size),
                                labels,
                                (batch, row, index) -> {});
                    }
                    unexpected(vertex.getLabelChunkUri(length));
                }
                for (PropertyGroup group : vertex.getPropertyGroups()) {
                    for (long i = 0; i < length && !full(); i++) {
                        long first = i * size;
                        URI path = vertex.getPropertyGroupChunkUri(group, i);
                        properties(path, group, Math.min(n - first, size), first);
                    }
                    unexpected(vertex.getPropertyGroupChunkUri(group, length));
                }
            }
            for (EdgeInfo edge : graph.getEdgeInfos()) {
                if (full()) return;
                if (!graph.hasVertexInfo(edge.getSrcType())
                        || !graph.hasVertexInfo(edge.getDstType())
                        || graph.getVertexInfo(edge.getSrcType()).getChunkSize()
                                != edge.getSrcChunkSize()
                        || graph.getVertexInfo(edge.getDstType()).getChunkSize()
                                != edge.getDstChunkSize()) {
                    issue(
                            Code.METADATA,
                            graph.getStoreUri(edge),
                            "Undeclared endpoint or incompatible chunk size");
                    continue;
                }
                Long sources = counts.get(edge.getSrcType());
                Long destinations = counts.get(edge.getDstType());
                if (sources == null || destinations == null) continue;
                Long reference = null;
                for (AdjListType layout : edge.getAdjacentLists().keySet()) {
                    if (full()) return;
                    Long total = layout(edge, layout, sources, destinations);
                    if (total == null) continue;
                    if (reference != null && !reference.equals(total)) {
                        issue(
                                Code.INVALID_COUNT,
                                edge.getAdjacentListUri(layout),
                                "Layouts disagree on number of edges: "
                                        + reference
                                        + " vs "
                                        + total);
                    }
                    reference = total;
                }
            }
        }

        private Long layout(EdgeInfo edge, AdjListType layout, long sources, long destinations) {
            boolean bySource = layout.getAlignedBy().equals("src");
            long n = bySource ? sources : destinations;
            long size = bySource ? edge.getSrcChunkSize() : edge.getDstChunkSize();
            URI path = edge.getVerticesNumFileUri(layout);
            Long declared = count(path);
            if (declared != null && declared != n)
                issue(
                        Code.INVALID_COUNT,
                        path,
                        "Expected " + n + " aligned vertices, got " + declared);
            long length = ChunkMath.chunkCount(n, size);
            long total = 0;
            boolean complete = true;
            for (long part = 0; part < length && !full(); part++) {
                Long rows = count(edge.getEdgesNumFileUri(layout, part));
                if (rows == null) {
                    complete = false;
                    continue;
                }
                total = Math.addExact(total, rows);
                long first = part * size;
                long vertices = Math.min(n - first, size);
                OffsetChunk offsets =
                        layout.isOrdered()
                                ? offsets(
                                        edge.getOffsetChunkUri(layout, part), part, vertices, rows)
                                : null;
                long chunks = ChunkMath.chunkCount(rows, edge.getChunkSize());
                for (long i = 0; i < chunks && !full(); i++) {
                    long start = i * edge.getChunkSize();
                    long expected = Math.min(rows - start, edge.getChunkSize());
                    URI uri = edge.getAdjacentListChunkUri(layout, part, i);
                    scan(
                            uri,
                            expected,
                            ChunkSchemas.TOPOLOGY,
                            (batch, row, index) -> {
                                long src = number(batch, row, 0);
                                long dst = number(batch, row, 1);
                                long id = bySource ? src : dst;
                                if (src < 0
                                        || src >= sources
                                        || dst < 0
                                        || dst >= destinations
                                        || id < first
                                        || id >= first + vertices) {
                                    throw new Violation(
                                            Code.INVALID_ENDPOINT,
                                            "Row "
                                                    + index
                                                    + " references "
                                                    + src
                                                    + " -> "
                                                    + dst
                                                    + " outside its vertex range");
                                }
                                if (offsets != null) {
                                    EdgeRange range = offsets.rangeFor(id - first);
                                    if (start + index < range.begin()
                                            || start + index >= range.end()) {
                                        throw new Violation(
                                                Code.INVALID_OFFSET,
                                                "Row "
                                                        + index
                                                        + " disagrees with offsets for vertex "
                                                        + id);
                                    }
                                }
                            });
                    for (PropertyGroup group : edge.getPropertyGroups()) {
                        properties(
                                edge.getPropertyGroupChunkUri(group, layout, part, i),
                                group,
                                expected,
                                -1);
                    }
                }
                unexpected(edge.getAdjacentListChunkUri(layout, part, chunks));
                for (PropertyGroup group : edge.getPropertyGroups())
                    unexpected(edge.getPropertyGroupChunkUri(group, layout, part, chunks));
            }
            unexpected(edge.getEdgesNumFileUri(layout, length));
            if (layout.isOrdered()) unexpected(edge.getOffsetChunkUri(layout, length));
            return complete ? total : null;
        }

        private void properties(URI uri, PropertyGroup group, long expected, long first) {
            Schema columns = ChunkSchemas.properties(group, first >= 0);
            scan(
                    uri,
                    expected,
                    columns,
                    (batch, row, index) -> {
                        if (first >= 0 && number(batch, row, 0) != first + index)
                            throw new Violation(
                                    Code.INVALID_VERTEX_INDEX,
                                    "Row " + index + " should have ID " + (first + index));
                    });
        }

        private OffsetChunk offsets(URI path, long part, long vertices, long expected) {
            // Grow with actual rows instead of trusting an unverified count to size an array.
            List<Long> values = new ArrayList<>();
            if (!scan(
                    path,
                    Math.addExact(vertices, 1),
                    ChunkSchemas.OFFSETS,
                    (batch, row, index) -> values.add(number(batch, row, 0)))) return null;
            try {
                OffsetChunk offsets =
                        OffsetChunk.of(part, values.stream().mapToLong(Long::longValue).toArray());
                offsets.validateEdgeCount(expected);
                return offsets;
            } catch (IllegalArgumentException error) {
                issue(Code.INVALID_OFFSET, path, describe(error));
                return null;
            }
        }

        private Long count(URI path) {
            if (full()) return null;
            URI uri = root.resolve(path);
            try {
                if (missing(uri)) return null;
                return ControlFiles.readNonNegativeLong(storage, uri);
            } catch (IllegalArgumentException e) {
                issue(Code.INVALID_COUNT, uri, describe(e));
            } catch (IOException e) {
                issue(Code.UNREADABLE, uri, describe(e));
            }
            return null;
        }

        private boolean missing(URI uri) throws IOException {
            if (storage.exists(uri)) return false;
            issue(Code.MISSING_FILE, uri, "Required file is missing");
            return true;
        }

        private void unexpected(URI path) {
            if (full()) return;
            URI uri = root.resolve(path);
            try {
                if (storage.exists(uri))
                    issue(Code.UNEXPECTED_FILE, uri, "File extends past the declared count");
            } catch (IOException e) {
                issue(Code.UNREADABLE, uri, describe(e));
            }
        }

        private boolean scan(URI path, long expected, Schema columns, RowCheck check) {
            if (full()) return false;
            URI uri = root.resolve(path);
            try {
                if (missing(uri)) return false;
                Projection projection =
                        Projection.of(
                                columns.fields().stream()
                                        .map(f -> ColumnRef.of(f.name()))
                                        .toArray(ColumnRef[]::new));
                ReadRequest request =
                        ReadRequest.builder(uri)
                                .inputSchema(columns)
                                .projection(projection)
                                .build();
                long rows = 0;
                try (BatchCursor cursor = reader.read(request).cursor()) {
                    while (cursor.next()) {
                        RecordBatch batch = cursor.batch();
                        if (batch.columnCount() != columns.fields().size())
                            throw new Violation(
                                    Code.COLUMN_TYPE, "Unexpected projected column count");
                        for (int i = 0; i < columns.fields().size(); i++) {
                            Field field = columns.fields().get(i);
                            Field actual = batch.schema().fields().get(i);
                            if (!field.name().equals(actual.name())
                                    || !matches(field.type(), actual.type()))
                                throw new Violation(
                                        Code.COLUMN_TYPE, "Incompatible type for " + field.name());
                        }
                        for (int row = 0; row < batch.rowCount(); row++) {
                            if (rows >= expected)
                                throw new Violation(
                                        Code.ROW_COUNT, "More than " + expected + " rows");
                            for (int i = 0; i < columns.fields().size(); i++) {
                                Field field = columns.fields().get(i);
                                if (!field.nullable() && batch.column(i).isNull(row))
                                    throw new Violation(
                                            Code.COLUMN_TYPE,
                                            "Null in required column "
                                                    + field.name()
                                                    + " at row "
                                                    + rows);
                            }
                            check.accept(batch, row, rows++);
                        }
                    }
                }
                if (rows != expected)
                    throw new Violation(
                            Code.ROW_COUNT, "Expected " + expected + " rows, got " + rows);
                return true;
            } catch (Violation e) {
                issue(e.code, uri, e.getMessage());
            } catch (IOException | RuntimeException e) {
                issue(Code.UNREADABLE, uri, describe(e));
            }
            return false;
        }
    }

    private interface RowCheck {
        void accept(RecordBatch batch, int row, long index);
    }

    private static long number(RecordBatch batch, int row, int column) {
        Object value = batch.column(column).getObject(row);
        if (!(value instanceof Long))
            throw new Violation(Code.COLUMN_TYPE, "Expected non-null INT64 at row " + row);
        return (Long) value;
    }

    private static boolean matches(ColumnType expected, ColumnType actual) {
        if (expected.kind() != actual.kind()) return false;
        return expected.kind() != ColumnType.Kind.LIST
                || matches(
                        expected.elementType().orElseThrow(), actual.elementType().orElseThrow());
    }

    private static final class Violation extends RuntimeException {
        private final Code code;

        Violation(Code code, String message) {
            super(message);
            this.code = code;
        }
    }
}
