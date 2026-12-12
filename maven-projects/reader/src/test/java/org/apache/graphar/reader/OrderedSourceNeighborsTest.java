/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding FIXTUREright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a FIXTURE of the License at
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.graphar.info.loader.impl.LocalFileSystemStringGraphInfoLoader;
import org.apache.graphar.io.RowRange;
import org.apache.graphar.io.parquet.ParquetPhysicalReader;
import org.apache.graphar.storage.local.LocalStorage;
import org.junit.Test;

/** Reads the canonical Spark and Arrow files directly, including chunks without page indexes. */
public class OrderedSourceNeighborsTest {
    private static final String EDGES = "edge/person_knows_person/ordered_by_source/";
    private static final Path FIXTURE = GraphReaderFixtureTest.FIXTURE;

    private final CountingStorage storage = new CountingStorage(new LocalStorage());
    private final CapturingPhysicalReader physicalReader =
            new CapturingPhysicalReader(new ParquetPhysicalReader(storage));

    @Test
    public void readsOnlyTheOffsetPairAndTheDestinationRowsOfOneVertex() throws Exception {
        OrderedSourceEdgeReader edges = edges();

        List<Long> neighbors;
        try (EdgeCursor cursor = edges.neighbors(297)) {
            neighbors = destinations(cursor);
            assertEquals(2, cursor.reports().size());
        }

        assertEquals(GraphReaderFixtureTest.NEIGHBORS_OF_297, neighbors);
        assertEquals(
                List.of(
                        uri(EDGES + "offset/chunk2"),
                        uri(EDGES + "adj_list/part2/chunk0"),
                        uri(EDGES + "adj_list/part2/chunk1")),
                storage.inputs);
        GraphReaderFixtureTest.assertRequest(
                physicalReader.requests.get(0),
                FIXTURE,
                EDGES + "offset/chunk2",
                List.of("_graphArOffset"),
                new RowRange(97, 99));
        GraphReaderFixtureTest.assertRequest(
                physicalReader.requests.get(1),
                FIXTURE,
                EDGES + "adj_list/part2/chunk0",
                List.of(EdgeCursor.DESTINATION_COLUMN),
                new RowRange(1008, 1024));
        GraphReaderFixtureTest.assertRequest(
                physicalReader.requests.get(2),
                FIXTURE,
                EDGES + "adj_list/part2/chunk1",
                List.of(EdgeCursor.DESTINATION_COLUMN),
                new RowRange(0, 37));
    }

    @Test
    public void agreesWithAScanOfTheCanonicalFilesForEveryVertex() throws Exception {
        Map<Long, List<Long>> expected = new HashMap<>();
        try (EdgeCursor cursor =
                new GraphReaderFixtureTest()
                        .graph(GraphReaderFixtureTest.FIXTURE)
                        .edge("person", "knows", "person")
                        .scanEdges()) {
            while (cursor.next()) {
                expected.computeIfAbsent(cursor.edge().source(), unused -> new ArrayList<>())
                        .add(cursor.edge().destination());
            }
        }
        OrderedSourceEdgeReader edges = edges();

        long total = 0;
        long count = edges.vertexCount();
        for (long vertex = 0; vertex < count; vertex++) {
            try (EdgeCursor cursor = edges.neighbors(vertex)) {
                List<Long> neighbors = destinations(cursor);
                assertEquals(expected.getOrDefault(vertex, List.of()), neighbors);
                total += neighbors.size();
            }
        }
        assertEquals(6626L, total);
    }

    @Test
    public void joinsEdgePropertiesOfOneSourceVertex() throws Exception {
        List<GraphEdge> read = new ArrayList<>();
        try (EdgeCursor cursor = edges().edges(297, List.of("creationDate"))) {
            while (cursor.next()) {
                read.add(cursor.edge());
            }
        }

        assertEquals(53, read.size());
        for (GraphEdge edge : read) {
            assertEquals(297L, edge.source());
        }
        assertEquals("2012-03-05T05:51:04.681+0000", read.get(0).properties().get("creationDate"));
        assertEquals("2012-03-07T06:38:36.410+0000", read.get(52).properties().get("creationDate"));
        assertEquals(5, physicalReader.requests.size());
        GraphReaderFixtureTest.assertRequest(
                physicalReader.requests.get(4),
                FIXTURE,
                EDGES + "creationDate/part2/chunk1",
                List.of("creationDate"),
                new RowRange(0, 37));
    }

    @Test
    public void opensNoAdjacencyChunkForAVertexWithoutEdges() throws Exception {
        try (EdgeCursor cursor = edges().neighbors(200)) {
            assertFalse(cursor.next());
        }

        assertEquals(List.of(uri(EDGES + "offset/chunk2")), storage.inputs);
    }

    @Test
    public void rejectsAVertexBeyondTheLastOffsetPair() throws Exception {
        IllegalArgumentException failure =
                assertThrows(IllegalArgumentException.class, () -> edges().neighbors(903));

        assertTrue(failure.getMessage(), failure.getMessage().contains("no offset pair"));
    }

    private OrderedSourceEdgeReader edges() throws IOException {
        return GraphReader.open(
                        FIXTURE.resolve("ldbc_sample.graph.yml").toUri(),
                        new LocalFileSystemStringGraphInfoLoader(),
                        storage,
                        physicalReader)
                .edge("person", "knows", "person");
    }

    private static URI uri(String path) {
        return FIXTURE.toUri().resolve(path);
    }

    private static List<Long> destinations(EdgeCursor cursor) throws IOException {
        List<Long> destinations = new ArrayList<>();
        while (cursor.next()) {
            destinations.add(cursor.edge().destination());
        }
        return destinations;
    }
}
