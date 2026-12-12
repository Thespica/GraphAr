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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import org.apache.graphar.io.parquet.ParquetPhysicalReader;
import org.apache.graphar.io.parquet.ParquetPhysicalWriter;
import org.apache.graphar.reader.EdgeCursor;
import org.apache.graphar.reader.GraphReader;
import org.apache.graphar.reader.OrderedSourceEdgeReader;
import org.apache.graphar.reader.VertexCursor;
import org.apache.graphar.storage.local.LocalStorage;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class GraphWriterTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private final LocalStorage storage = new LocalStorage();

    private final URI directory() {
        return folder.getRoot().toURI();
    }

    private GraphInfo schema(String prefix, AdjListType... layouts) {
        List<AdjacentList> lists = new ArrayList<>();
        for (AdjListType layout : layouts)
            lists.add(new AdjacentList(layout, FileType.PARQUET, layout + "/"));
        VertexInfo vertex =
                new VertexInfo(
                        "user",
                        2,
                        List.of(
                                new PropertyGroup(
                                        List.of(new Property("id", DataType.INT64, true, false)),
                                        FileType.PARQUET,
                                        "id"),
                                new PropertyGroup(
                                        List.of(
                                                new Property(
                                                        "tags",
                                                        DataType.listOf(DataType.STRING),
                                                        false,
                                                        true)),
                                        FileType.PARQUET,
                                        "tags/")),
                        prefix,
                        "gar/v1");
        EdgeInfo edge =
                new EdgeInfo(
                        "user",
                        "likes",
                        "user",
                        2,
                        2,
                        2,
                        true,
                        "edge/likes/",
                        "gar/v1",
                        lists,
                        List.of(
                                new PropertyGroup(
                                        List.of(new Property("score", DataType.INT32, false, true)),
                                        FileType.PARQUET,
                                        "score/")));
        return new GraphInfo("social", List.of(vertex), List.of(edge), "ignored/", "gar/v1");
    }

    private GraphWriter writer(GraphInfo schema) throws IOException {
        return new GraphWriter(
                schema, directory(), storage, FileType.PARQUET, new ParquetPhysicalWriter(storage));
    }

    private GraphWriter withUsers(AdjListType... layouts) throws IOException {
        GraphWriter writer = writer(schema("vertex/user", layouts));
        writer.writeVertices(
                "user",
                List.of(
                        Map.of("id", 100L, "tags", List.of("a", "b")),
                        Map.of("id", 101L),
                        Map.of("id", 102L),
                        Map.of("id", 103L),
                        Map.of("id", 104L)));
        return writer;
    }

    private GraphReader read(WriteStatistics result) throws IOException {
        return GraphReader.open(
                result.graphUri(),
                new LocalFileSystemStringGraphInfoLoader(),
                storage,
                new ParquetPhysicalReader(storage));
    }

    @Test
    public void streamsAcrossBoundariesAndEmptyPartitions() throws Exception {
        GraphWriter writer = withUsers(AdjListType.ordered_by_source);
        writer.writeEdges(
                "user",
                "likes",
                "user",
                List.of(
                        new EdgeRecord(0, 3, Map.of("score", 7)),
                        new EdgeRecord(0, 4),
                        new EdgeRecord(0, 2),
                        new EdgeRecord(4, 0)));
        assertFalse(storage.exists(directory().resolve("social.graph.yml")));
        WriteStatistics result = writer.finish();
        assertEquals(Map.of("user", 5L), result.vertexCounts());
        assertEquals(Map.of("user_likes_user", 4L), result.edgeCounts());
        assertEquals(15, result.chunkCount());
        assertThrows(IllegalStateException.class, writer::finish);
        GraphReader graph = read(result);
        try (VertexCursor v = graph.scanVertices("user")) {
            assertTrue(v.next());
            assertEquals(List.of("a", "b"), v.properties().get("tags"));
            assertTrue(v.next());
            assertNull(v.properties().get("tags"));
        }
        OrderedSourceEdgeReader edges = graph.edge("user", "likes", "user");
        assertEquals(4, edges.edgeCount());
        try (EdgeCursor cursor = edges.edges(0, List.of("score"))) {
            assertTrue(cursor.next());
            assertEquals(7, cursor.edge().properties().get("score"));
            assertTrue(cursor.next());
            assertNull(cursor.edge().properties().get("score"));
            assertTrue(cursor.next());
            assertEquals(2, cursor.edge().destination());
            assertFalse(cursor.next());
        }
        try (EdgeCursor empty = edges.neighbors(3)) {
            assertFalse(empty.next());
        }
        try (EdgeCursor last = edges.neighbors(4)) {
            assertTrue(last.next());
            assertEquals(0, last.edge().destination());
            assertFalse(last.next());
        }
        assertThrows(
                IOException.class,
                () -> writer(schema("vertex/user", AdjListType.ordered_by_source)));
    }

    @Test
    public void rejectsUnsortedEdgesAndCannotPublishAfterFailure() throws Exception {
        GraphWriter writer = withUsers(AdjListType.ordered_by_source);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        writer.writeEdges(
                                "user",
                                "likes",
                                "user",
                                List.of(new EdgeRecord(1, 3), new EdgeRecord(0, 4))));
        assertThrows(IllegalStateException.class, writer::finish);
        assertFalse(storage.exists(directory().resolve("social.graph.yml")));
    }

    @Test
    public void explicitSortingWritesEveryDeclaredLayout() throws Exception {
        GraphWriter writer =
                withUsers(
                        AdjListType.ordered_by_source,
                        AdjListType.ordered_by_dest,
                        AdjListType.unordered_by_source);
        writer.writeEdges(
                "user",
                "likes",
                "user",
                List.of(new EdgeRecord(4, 0), new EdgeRecord(2, 4)),
                GraphWriter.EdgeOrder.SORT_IN_MEMORY);
        WriteStatistics result = writer.finish();
        assertEquals(Map.of("user_likes_user", 2L), result.edgeCounts());
        assertTrue(storage.exists(directory().resolve("edge/likes/ordered_by_dest/offset/chunk0")));
        assertTrue(
                storage.exists(
                        directory()
                                .resolve("edge/likes/unordered_by_source/adj_list/part2/chunk0")));
        try (EdgeCursor c = read(result).edge("user", "likes", "user").scanEdges()) {
            assertTrue(c.next());
            assertEquals(2, c.edge().source());
        }
    }

    @Test
    public void scansAndLooksUpBothDirectionsWithAndWithoutOffsets() throws Exception {
        GraphWriter writer = withUsers(AdjListType.values());
        writer.writeEdges(
                "user",
                "likes",
                "user",
                List.of(
                        new EdgeRecord(4, 0, Map.of("score", 1)),
                        new EdgeRecord(2, 4, Map.of("score", 2)),
                        new EdgeRecord(3, 3, Map.of("score", 3))),
                GraphWriter.EdgeOrder.SORT_IN_MEMORY);
        GraphReader graph = read(writer.finish());
        for (AdjListType layout : AdjListType.values()) {
            org.apache.graphar.reader.EdgeReader edges =
                    graph.edge("user", "likes", "user", layout);
            assertEquals(3L, edges.edgeCount());
            boolean source = layout.getAlignedBy().equals("src");
            try (EdgeCursor cursor = edges.edges(source ? 2L : 4L, List.of("score"))) {
                assertTrue(cursor.next());
                assertEquals(2L, cursor.edge().source());
                assertEquals(4L, cursor.edge().destination());
                assertEquals(2, cursor.edge().properties().get("score"));
                assertFalse(cursor.next());
            }
            try (EdgeCursor cursor = edges.scanEdges()) {
                long n = 0;
                while (cursor.next()) n++;
                assertEquals(3L, n);
            }
        }
    }

    @Test
    public void forbidsMultipleLayoutsInStreamingMode() throws Exception {
        GraphWriter writer = withUsers(AdjListType.ordered_by_dest, AdjListType.ordered_by_source);
        assertThrows(
                IllegalArgumentException.class,
                () -> writer.writeEdges("user", "likes", "user", List.of()));
    }

    @Test
    public void checksEndpointBoundsAndMissingTypes() throws Exception {
        GraphWriter writer = withUsers(AdjListType.ordered_by_source);
        assertThrows(
                IllegalArgumentException.class,
                () -> writer.writeEdges("user", "likes", "user", List.of(new EdgeRecord(0, 5))));
        assertThrows(IllegalStateException.class, writer::finish);
    }

    @Test
    public void rejectsUnsafePrefixesBeforeWriting() {
        for (String prefix :
                List.of(
                        "/abs/",
                        "../outside/",
                        "a/%2e%2e/b",
                        "a%2Fb/",
                        "file:///outside/",
                        "//host/a/")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> writer(schema(prefix, AdjListType.ordered_by_source)));
        }
        assertEquals(0, folder.getRoot().list().length);
    }

    @Test
    public void refusesToOverwriteAnExistingChunk() throws Exception {
        GraphInfo graph = schema("vertex/user/", AdjListType.ordered_by_source);
        java.nio.file.Path path = folder.getRoot().toPath().resolve("vertex/user/id/chunk0");
        java.nio.file.Files.createDirectories(path.getParent());
        java.nio.file.Files.writeString(path, "original");
        GraphWriter writer =
                new GraphWriter(graph, directory(), storage, new ParquetPhysicalWriter(storage));
        assertThrows(
                IOException.class, () -> writer.writeVertices("user", List.of(Map.of("id", 1L))));
        assertEquals("original", java.nio.file.Files.readString(path));
        assertThrows(IllegalStateException.class, writer::finish);
        assertFalse(storage.exists(directory().resolve("social.graph.yml")));
    }

    @Test
    public void emptyTypesProduceReadableCounts() throws Exception {
        GraphWriter writer = writer(schema("vertex/user/", AdjListType.ordered_by_source));
        writer.writeVertices("user", List.of());
        writer.writeEdges("user", "likes", "user", List.of());
        GraphReader graph = read(writer.finish());
        try (VertexCursor v = graph.scanVertices("user");
                EdgeCursor e = graph.edge("user", "likes", "user").scanEdges()) {
            assertFalse(v.next());
            assertFalse(e.next());
        }
    }

    @Test
    public void refusesMissingPrimaryKey() throws Exception {
        GraphInfo schema = schema("vertex/user/", AdjListType.ordered_by_source);
        GraphWriter writer = writer(schema);
        assertThrows(
                IllegalArgumentException.class,
                () -> writer.writeVertices("user", List.of(Map.of())));
        assertThrows(IllegalStateException.class, writer::finish);
        assertFalse(storage.exists(directory().resolve("social.graph.yml")));
    }
}
