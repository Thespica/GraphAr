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

import static org.apache.graphar.reader.GraphReaderFixtureTest.FIXTURE;
import static org.apache.graphar.reader.GraphReaderFixtureTest.assertRequest;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.graphar.core.ChunkRange;
import org.apache.graphar.info.AdjacentList;
import org.apache.graphar.info.EdgeInfo;
import org.apache.graphar.info.GraphInfo;
import org.apache.graphar.info.PropertyGroup;
import org.apache.graphar.info.VertexInfo;
import org.apache.graphar.info.loader.impl.LocalFileSystemStringGraphInfoLoader;
import org.apache.graphar.info.type.AdjListType;
import org.apache.graphar.info.type.FileType;
import org.apache.graphar.io.BatchCursor;
import org.apache.graphar.io.RecordBatch;
import org.apache.graphar.io.RecordBatches;
import org.apache.graphar.io.RowRange;
import org.apache.graphar.io.Schema;
import org.apache.graphar.io.WriteMode;
import org.apache.graphar.io.WriteRequest;
import org.apache.graphar.io.parquet.ParquetPhysicalReader;
import org.apache.graphar.io.parquet.ParquetPhysicalWriter;
import org.apache.graphar.layout.ChunkSchemas;
import org.apache.graphar.layout.ControlFiles;
import org.apache.graphar.storage.local.LocalStorage;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ScanSplitsTest {
    private static final List<ChunkRange> THREE_SPLITS =
            List.of(new ChunkRange(0, 4), new ChunkRange(4, 7), new ChunkRange(7, 10));
    private static final List<String> DATES = List.of("creationDate");
    private final LocalStorage storage = new LocalStorage();
    private final CountingStorage controls = new CountingStorage(storage);
    private final ParquetPhysicalReader parquet = new ParquetPhysicalReader(storage, 8);
    private final CapturingPhysicalReader physical = new CapturingPhysicalReader(parquet);
    @Rule public TemporaryFolder dir = new TemporaryFolder();

    private GraphReader graph() throws IOException {
        return GraphReader.open(
                FIXTURE.resolve("ldbc_sample.graph.yml").toUri(),
                new LocalFileSystemStringGraphInfoLoader(),
                controls,
                physical);
    }

    @Test
    public void scansDisjointVertexChunksWithOriginalIds() throws Exception {
        GraphReader graph = graph();
        List<ChunkRange> splits = graph.vertexSplits("person", 3);
        assertEquals(THREE_SPLITS, splits);
        assertEquals(1, controls.inputs.size());
        long next = 0;
        for (ChunkRange range : splits) {
            try (VertexCursor cursor = graph.scanVertices("person", range, List.of())) {
                assertEquals(903, cursor.vertexCount());
                while (cursor.next()) assertEquals(next++, cursor.id());
                assertEquals(Math.min(903, 100 * range.end()), next);
            }
        }
        assertTrue(physical.requests.isEmpty());
        ChunkRange last = graph.vertexSplits("person", 100).get(9);
        assertEquals(new ChunkRange(9, 10), last);
        try (VertexCursor cursor = graph.scanVertices("person", last, List.of("firstName"))) {
            for (long id = 900; id < 903; id++) {
                assertTrue(cursor.next());
                assertEquals(id, cursor.id());
                assertEquals(Set.of("firstName"), cursor.properties().keySet());
            }
            assertFalse(cursor.next());
        }
        assertEquals(1, physical.requests.size());
        assertRequest(
                physical.requests.get(0),
                FIXTURE,
                "vertex/person/firstName_lastName_gender/chunk9",
                List.of("firstName"),
                new RowRange(0, 3));
    }

    @Test
    public void projectsLabelsOnlyForSelectedChunks() throws Exception {
        Path root = Path.of("../../testing/ldbc/parquet");
        VertexInfo vertex =
                new LocalFileSystemStringGraphInfoLoader()
                        .loadVertexInfo(root.resolve("organisation.vertex.yml").toUri());
        GraphInfo schema = new GraphInfo("org", List.of(vertex), List.of(), root.toUri(), "gar/v1");
        GraphReader graph = new GraphReader(schema, root.toUri(), storage, physical);
        try (VertexCursor cursor =
                graph.scanVertices("organisation", new ChunkRange(1, 2), List.of(), true)) {
            assertTrue(cursor.next());
            assertEquals(4096, cursor.id());
            assertFalse(cursor.labels().isEmpty());
            assertTrue(cursor.properties().isEmpty());
        }
        assertEquals(1, physical.requests.size());
        assertRequest(
                physical.requests.get(0),
                root,
                "vertex/organisation/labels/chunk1",
                vertex.getLabels(),
                new RowRange(0, 7955 - 4096));
    }

    @Test
    public void concurrentScansReproduceEachSampleLayoutInOrderIncludingProperties()
            throws Exception {
        EdgeInfo info = graph().edge("person", "knows", "person").edgeInfo();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            for (AdjListType layout : info.getAdjacentLists().keySet()) {
                EdgeReader reader = new EdgeReader(info, layout, FIXTURE.toUri(), storage, parquet);
                List<ChunkRange> splits = reader.splits(3);
                assertEquals(THREE_SPLITS, splits);
                List<Future<List<GraphEdge>>> tasks = new ArrayList<>();
                for (ChunkRange range : splits) {
                    tasks.add(pool.submit(() -> readEdges(reader, range)));
                }
                int count = 0;
                try (EdgeCursor full = reader.scanEdges(DATES)) {
                    for (Future<List<GraphEdge>> task : tasks) {
                        for (GraphEdge edge : task.get()) {
                            assertTrue(full.next());
                            assertEquals(full.edge().source(), edge.source());
                            assertEquals(full.edge().destination(), edge.destination());
                            assertEquals(full.edge().properties(), edge.properties());
                            count++;
                        }
                    }
                    assertFalse(full.next());
                }
                assertEquals(6626, count);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static List<GraphEdge> readEdges(EdgeReader reader, ChunkRange range)
            throws IOException {
        List<GraphEdge> rows = new ArrayList<>();
        try (EdgeCursor cursor = reader.scanEdges(range, DATES)) {
            while (cursor.next()) rows.add(cursor.edge());
        }
        return rows;
    }

    @Test
    public void opensOnlySelectedPartitionsAndAllTheirEdgeChunks() throws Exception {
        EdgeReader reader = graph().edge("person", "knows", "person");
        ChunkRange range = reader.splits(10).get(2);
        assertEquals(1, controls.inputs.size());
        controls.inputs.clear();
        try (EdgeCursor cursor = reader.scanEdges(range, DATES)) {
            assertEquals(1, controls.inputs.size());
            int count = 0;
            while (cursor.next()) {
                assertTrue(range.contains(cursor.edge().source() / 100));
                count++;
            }
            assertEquals(1077, count);
        }
        assertEquals(2, controls.inputs.size());
        assertTrue(controls.inputs.get(1).getPath().endsWith("/edge_count2"));
        assertEquals(4, physical.requests.size());
        assertRequest(
                physical.requests.get(3),
                FIXTURE,
                "edge/person_knows_person/ordered_by_source/creationDate/part2/chunk1",
                DATES,
                new RowRange(0, 53));
    }

    @Test
    public void unorderedDestinationsUseDestinationChunkSizeAndSkipEmptyPartitions()
            throws Exception {
        // The sample has no unordered destination layout. Use different endpoint chunk sizes.
        PropertyGroup dates =
                graph().edge("person", "knows", "person").edgeInfo().getPropertyGroups().get(0);
        AdjListType layout = AdjListType.unordered_by_dest;
        EdgeInfo info =
                new EdgeInfo(
                        "user",
                        "joins",
                        "group",
                        10,
                        200,
                        100,
                        true,
                        "edge/",
                        "gar/v1",
                        List.of(new AdjacentList(layout, FileType.PARQUET, "unordered_by_dest/")),
                        List.of(dates));
        URI root = dir.getRoot().toURI();
        ControlFiles.writeCount(storage, root.resolve(info.getVerticesNumFileUri(layout)), 400);
        ControlFiles.writeCount(storage, root.resolve(info.getEdgesNumFileUri(layout, 1)), 0);
        ControlFiles.writeCount(storage, root.resolve(info.getEdgesNumFileUri(layout, 2)), 2);
        writeChunk(
                root.resolve(info.getAdjacentListChunkUri(layout, 2, 0)),
                ChunkSchemas.TOPOLOGY,
                List.of(List.of(17L, 267L), List.of(50L, 201L)));
        writeChunk(
                root.resolve(info.getPropertyGroupChunkUri(dates, layout, 2, 0)),
                ChunkSchemas.properties(dates, false),
                List.of(List.of("first"), List.of("second")));
        EdgeReader reader = new EdgeReader(info, layout, root, storage, physical);
        assertEquals(4, reader.splits(8).size());
        try (EdgeCursor cursor = reader.scanEdges(new ChunkRange(1, 2), DATES)) {
            assertFalse(cursor.next());
        }
        assertTrue(physical.requests.isEmpty());
        // Adjacent partitions 0 and 3 have no count file, so opening either would fail.
        List<GraphEdge> rows = readEdges(reader, new ChunkRange(1, 3));
        assertEquals(2, rows.size());
        assertEquals(17, rows.get(0).source());
        assertEquals(267, rows.get(0).destination());
        assertEquals("first", rows.get(0).properties().get("creationDate"));
        assertEquals(50, rows.get(1).source());
        assertEquals(201, rows.get(1).destination());
        assertEquals("second", rows.get(1).properties().get("creationDate"));
    }

    private void writeChunk(URI uri, Schema schema, List<? extends List<?>> rows)
            throws IOException {
        RecordBatch batch = RecordBatches.ofRows(schema, rows);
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
            new ParquetPhysicalWriter(storage)
                    .write(new WriteRequest(uri, schema, WriteMode.CREATE_NEW), cursor);
        }
    }

    @Test
    public void acceptsEmptyScansAndRejectsInvalidRequests() throws Exception {
        URI root = dir.getRoot().toURI();
        GraphInfo info = graph().graphInfo();
        GraphReader graph = new GraphReader(info, root, storage, physical);
        EdgeReader reader = graph.edge("person", "knows", "person");
        ControlFiles.writeCount(
                storage, root.resolve(info.getVertexInfo("person").getVerticesNumFileUri()), 0);
        ControlFiles.writeCount(
                storage,
                root.resolve(
                        reader.edgeInfo().getVerticesNumFileUri(AdjListType.ordered_by_source)),
                0);
        assertTrue(graph.vertexSplits("person", 1).isEmpty());
        assertTrue(reader.splits(3).isEmpty());
        ChunkRange empty = new ChunkRange(0, 0);
        try (VertexCursor vertices = graph.scanVertices("person", empty, List.of("id"));
                EdgeCursor edges = reader.scanEdges(empty, DATES)) {
            assertFalse(vertices.next());
            assertFalse(edges.next());
        }
        assertThrows(IllegalArgumentException.class, () -> graph.vertexSplits("person", 0));
        assertThrows(IllegalArgumentException.class, () -> reader.splits(-1));
        assertThrows(
                NullPointerException.class, () -> graph.scanVertices("person", null, List.of()));
        assertThrows(NullPointerException.class, () -> reader.scanEdges(null, DATES));
        assertThrows(
                IllegalArgumentException.class,
                () -> graph.scanVertices("person", new ChunkRange(0, 1), List.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> reader.scanEdges(new ChunkRange(1, 1), DATES));
        assertTrue(physical.requests.isEmpty());
    }

    @Test
    public void handlesLargeRangesWithoutMaterializingEverySplitOrOverflowingIds()
            throws Exception {
        List<ChunkRange> splits = new ScanSplits(Long.MAX_VALUE, Integer.MAX_VALUE);
        assertEquals(Long.MAX_VALUE, splits.get(Integer.MAX_VALUE - 1).end());
        URI root = dir.getRoot().toURI();
        VertexInfo vertex = new VertexInfo("v", Long.MAX_VALUE - 1, List.of(), "v/", "gar/v1");
        GraphInfo info = new GraphInfo("large", List.of(vertex), List.of(), root, "gar/v1");
        GraphReader graph = new GraphReader(info, root, storage, physical);
        ControlFiles.writeCount(
                storage, root.resolve(vertex.getVerticesNumFileUri()), Long.MAX_VALUE);
        try (VertexCursor cursor = graph.scanVertices("v", new ChunkRange(1, 2), List.of())) {
            assertTrue(cursor.next());
            assertEquals(Long.MAX_VALUE - 1, cursor.id());
            assertFalse(cursor.next());
        }
        try (VertexCursor cursor = graph.scanVertices("v", new ChunkRange(2, 2), List.of())) {
            assertFalse(cursor.next());
        }
    }
}
