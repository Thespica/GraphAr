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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.graphar.info.AdjacentList;
import org.apache.graphar.info.EdgeInfo;
import org.apache.graphar.info.GraphInfo;
import org.apache.graphar.info.Property;
import org.apache.graphar.info.PropertyGroup;
import org.apache.graphar.info.VertexInfo;
import org.apache.graphar.info.loader.impl.LocalFileSystemStringGraphInfoLoader;
import org.apache.graphar.info.type.AdjListType;
import org.apache.graphar.info.type.DataType;
import org.apache.graphar.info.type.FileType;
import org.apache.graphar.io.BatchCursor;
import org.apache.graphar.io.ColumnType;
import org.apache.graphar.io.Field;
import org.apache.graphar.io.ReadRequest;
import org.apache.graphar.io.RecordBatch;
import org.apache.graphar.io.RecordBatches;
import org.apache.graphar.io.Schema;
import org.apache.graphar.io.WriteMode;
import org.apache.graphar.io.WriteRequest;
import org.apache.graphar.io.parquet.ParquetPhysicalReader;
import org.apache.graphar.io.parquet.ParquetPhysicalWriter;
import org.apache.graphar.reader.GraphReader;
import org.apache.graphar.reader.VertexCursor;
import org.apache.graphar.storage.local.LocalStorage;
import org.apache.graphar.validator.ValidationIssue.Code;
import org.apache.graphar.writer.EdgeRecord;
import org.apache.graphar.writer.GraphWriter;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class DatasetValidatorTest {
    @Rule public final TemporaryFolder dir = new TemporaryFolder();
    private final LocalStorage storage = new LocalStorage();
    private final LocalFileSystemStringGraphInfoLoader loader =
            new LocalFileSystemStringGraphInfoLoader();
    private final ParquetPhysicalReader reader = new ParquetPhysicalReader(storage);
    private final ParquetPhysicalWriter writer = new ParquetPhysicalWriter(storage);
    private final DatasetValidator validator = new DatasetValidator(storage, reader);

    @Test
    public void canonicalDatasetIsValidAcrossThreeLayouts() {
        URI graph = Path.of("../../testing/ldbc_sample/parquet/ldbc_sample.graph.yml").toUri();
        ValidationReport report = validator.validate(graph, loader);
        assertTrue(report.issues().toString(), report.isValid());
    }

    @Test
    public void labelsRoundTripAcrossVertexChunks() throws Exception {
        URI root = Path.of("../../testing/ldbc/parquet").toUri();
        VertexInfo vertex = loader.loadVertexInfo(root.resolve("organisation.vertex.yml"));
        GraphInfo schema =
                new GraphInfo(
                        "org",
                        List.of(vertex),
                        List.of(),
                        root,
                        "gar/v1",
                        vertex.getLabels(),
                        Map.of("source", "ldbc"));
        GraphReader input = new GraphReader(schema, root, storage, reader);
        List<Map<String, Object>> rows = new ArrayList<>();
        try (VertexCursor cursor = input.scanVertices("organisation")) {
            while (cursor.next()) {
                Map<String, Object> copy = new LinkedHashMap<>(cursor.properties());
                copy.put(GraphWriter.LABELS, cursor.labels());
                rows.add(copy);
            }
        }
        assertEquals(7955, rows.size());
        assertEquals(Set.of("company", "public"), rows.get(0).get(GraphWriter.LABELS));
        assertEquals(Set.of("company"), rows.get(1).get(GraphWriter.LABELS));
        GraphWriter output =
                new GraphWriter(schema, dir.getRoot().toURI(), storage, FileType.PARQUET, writer);
        output.writeVertices("organisation", rows);
        URI yaml = output.finish().graphUri();
        ValidationReport report = validator.validate(yaml);
        assertTrue(report.issues().toString(), report.isValid());
        GraphReader copy = GraphReader.open(yaml, storage, reader);
        assertEquals(schema.getExtraInfo(), copy.graphInfo().getExtraInfo());
        assertEquals(schema.getLabels(), copy.graphInfo().getLabels());
        try (VertexCursor cursor = copy.scanVertices("organisation", List.of(), true)) {
            for (Map<String, Object> expected : rows) {
                assertTrue(cursor.next());
                assertTrue(cursor.properties().isEmpty());
                assertEquals(expected.get(GraphWriter.LABELS), cursor.labels());
            }
            assertFalse(cursor.next());
        }
        Path chunk = file("vertex/organisation/labels/chunk0");
        Files.delete(chunk);
        assertIssue(yaml, Code.MISSING_FILE, chunk);
        try (VertexCursor projected = copy.scanVertices("organisation", List.of("id"))) {
            assertTrue(projected.next());
            assertTrue(projected.labels().isEmpty());
            assertEquals(rows.get(0).get("id"), projected.properties().get("id"));
        }
    }

    private URI create() throws IOException {
        Property id = new Property("id", DataType.INT64, true, false);
        VertexInfo vertices =
                new VertexInfo(
                        "user",
                        3,
                        List.of(new PropertyGroup(List.of(id), FileType.PARQUET, "id/")),
                        "user/",
                        "gar/v1");
        EdgeInfo edges =
                new EdgeInfo(
                        "user",
                        "follows",
                        "user",
                        2,
                        3,
                        3,
                        true,
                        "follows/",
                        "gar/v1",
                        List.of(
                                new AdjacentList(
                                        AdjListType.ordered_by_source, FileType.PARQUET, "out/")),
                        List.of());
        GraphInfo graph = new GraphInfo("demo", List.of(vertices), List.of(edges), "", "gar/v1");
        GraphWriter output =
                new GraphWriter(graph, dir.getRoot().toURI(), storage, FileType.PARQUET, writer);
        output.writeVertices("user", List.of(Map.of("id", 1), Map.of("id", 2), Map.of("id", 3)));
        output.writeEdges(
                "user", "follows", "user", List.of(new EdgeRecord(0, 2), new EdgeRecord(2, 1)));
        URI yaml = output.finish().graphUri();
        ValidationReport report = validator.validate(yaml, loader);
        assertTrue(report.issues().toString(), report.isValid());
        return yaml;
    }

    private Path file(String path) {
        return dir.getRoot().toPath().resolve(path);
    }

    private void assertIssue(URI graph, Code code, Path path) {
        ValidationReport report = validator.validate(graph, loader);
        assertFalse(report.isValid());
        assertTrue(
                report.issues().toString(),
                report.issues().stream()
                        .anyMatch(i -> i.code() == code && Path.of(i.uri()).equals(path)));
    }

    @Test
    public void locatesMissingChunksAndCapsReports() throws Exception {
        URI graph = create();
        Path chunk = file("user/id/chunk0");
        Files.delete(chunk);
        assertIssue(graph, Code.MISSING_FILE, chunk);
        Files.delete(file("follows/out/edge_count0"));
        ValidationReport report = new DatasetValidator(storage, reader, 1).validate(graph, loader);
        assertEquals(1, report.issues().size());
        assertTrue(report.truncated());
    }

    @Test
    public void detectsTruncatedAndInconsistentCounts() throws Exception {
        URI graph = create();
        Path count = file("follows/out/edge_count0");
        Files.write(count, new byte[2]);
        assertIssue(graph, Code.INVALID_COUNT, count);
        Files.write(
                count, ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(1).array());
        assertIssue(graph, Code.ROW_COUNT, file("follows/out/adj_list/part0/chunk0"));
        assertIssue(graph, Code.INVALID_OFFSET, file("follows/out/offset/chunk0"));
    }

    @Test
    public void detectsUnexpectedChunk() throws Exception {
        URI graph = create();
        Path extra = file("user/id/chunk1");
        Files.createFile(extra);
        assertIssue(graph, Code.UNEXPECTED_FILE, extra);
    }

    @Test
    public void detectsDecreasingOffset() throws Exception {
        URI graph = create();
        Path path = file("follows/out/offset/chunk0");
        replace(path, List.of(List.of(0L), List.of(2L), List.of(1L), List.of(2L)));
        assertIssue(graph, Code.INVALID_OFFSET, path);
    }

    @Test
    public void detectsEndpointOutsideDeclaredRange() throws Exception {
        URI graph = create();
        Path path = file("follows/out/adj_list/part0/chunk0");
        replace(path, List.of(List.of(0L, 3L), List.of(2L, 1L)));
        assertIssue(graph, Code.INVALID_ENDPOINT, path);
    }

    @Test
    public void rejectsInconsistentInternalIds() throws Exception {
        URI graph = create();
        Path path = file("user/id/chunk0");
        replace(path, List.of(List.of(0L, 1L), List.of(0L, 2L), List.of(2L, 3L)));
        assertIssue(graph, Code.INVALID_VERTEX_INDEX, path);
    }

    @Test
    public void rejectsNullPrimaryKeyInNullablePhysicalColumn() throws Exception {
        URI graph = create();
        Path path = file("user/id/chunk0");
        ColumnType type = ColumnType.of(ColumnType.Kind.INT64);
        Schema schema =
                new Schema(
                        List.of(
                                new Field("_graphArVertexIndex", type, false),
                                new Field("id", type, true)));
        replace(path, schema, List.of(List.of(0L, 1L), Arrays.asList(1L, null), List.of(2L, 3L)));
        assertIssue(graph, Code.COLUMN_TYPE, path);
    }

    @Test
    public void detectsMonotonicOffsetsPointingToWrongVertices() throws Exception {
        URI graph = create();
        Path offsets = file("follows/out/offset/chunk0");
        replace(offsets, List.of(List.of(0L), List.of(0L), List.of(1L), List.of(2L)));
        assertIssue(graph, Code.INVALID_OFFSET, file("follows/out/adj_list/part0/chunk0"));
    }

    @Test
    public void reportsMalformedMetadata() throws Exception {
        Path broken = file("broken.yml");
        Files.writeString(broken, "not: [valid");
        assertIssue(broken.toUri(), Code.METADATA, broken);
    }

    private void replace(Path file, List<List<Long>> rows) throws IOException {
        Schema schema;
        try (BatchCursor source = reader.read(ReadRequest.builder(file.toUri()).build()).cursor()) {
            assertTrue(source.next());
            schema = source.batch().schema();
        }
        replace(file, schema, rows);
    }

    private void replace(Path file, Schema schema, List<List<Long>> rows) throws IOException {
        writer.write(
                new WriteRequest(file.toUri(), schema, WriteMode.OVERWRITE),
                new BatchCursor() {
                    private boolean read;

                    @Override
                    public boolean next() {
                        if (read) return false;
                        read = true;
                        return true;
                    }

                    @Override
                    public RecordBatch batch() {
                        return RecordBatches.ofRows(schema, rows);
                    }

                    @Override
                    public void close() {}
                });
    }
}
