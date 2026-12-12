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
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.graphar.info.loader.impl.LocalFileSystemStringGraphInfoLoader;
import org.apache.graphar.info.type.FileType;
import org.apache.graphar.io.parquet.ParquetPhysicalReader;
import org.apache.graphar.io.parquet.ParquetPhysicalWriter;
import org.apache.graphar.reader.EdgeCursor;
import org.apache.graphar.reader.GraphEdge;
import org.apache.graphar.reader.GraphReader;
import org.apache.graphar.reader.VertexCursor;
import org.apache.graphar.storage.local.LocalStorage;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Cross-language fixture that can also produce a dataset for the native and Spark checks. */
public class LdbcRoundTripTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();
    private final LocalStorage storage = new LocalStorage();

    private GraphReader open(URI uri) throws IOException {
        return GraphReader.open(
                uri,
                new LocalFileSystemStringGraphInfoLoader(),
                storage,
                new ParquetPhysicalReader(storage));
    }

    @Test
    public void roundTripsCanonicalVerticesAndAllEdges() throws Exception {
        Path input =
                Path.of(
                        System.getProperty(
                                "graphar.interop.input",
                                "../../testing/ldbc_sample/parquet/ldbc_sample.graph.yml"));
        Path output =
                Path.of(
                        System.getProperty(
                                "graphar.interop.output", temporary.getRoot().getPath()));
        GraphReader source = open(input.toUri());
        GraphWriter writer =
                new GraphWriter(
                        source.graphInfo(),
                        output.toUri(),
                        storage,
                        FileType.PARQUET,
                        new ParquetPhysicalWriter(storage));
        List<Map<String, Object>> users = new ArrayList<>();
        try (VertexCursor vertices = source.scanVertices("person")) {
            while (vertices.next()) users.add(vertices.properties());
        }
        assertEquals(903, users.size());
        writer.writeVertices("person", users);
        List<EdgeRecord> records = new ArrayList<>();
        try (EdgeCursor edges =
                source.edge("person", "knows", "person").scanEdges(List.of("creationDate"))) {
            while (edges.next()) {
                GraphEdge edge = edges.edge();
                records.add(new EdgeRecord(edge.source(), edge.destination(), edge.properties()));
            }
        }
        assertEquals(6626, records.size());
        writer.writeEdges(
                "person", "knows", "person", records, GraphWriter.EdgeOrder.SORT_IN_MEMORY);
        GraphReader roundTrip = open(writer.finish().graphUri());
        try (VertexCursor vertices = roundTrip.scanVertices("person")) {
            for (Map<String, Object> expected : users) {
                assertTrue(vertices.next());
                assertEquals(expected, vertices.properties());
            }
            assertFalse(vertices.next());
        }
        try (EdgeCursor edges =
                roundTrip.edge("person", "knows", "person").scanEdges(List.of("creationDate"))) {
            for (EdgeRecord expected : records) {
                assertTrue(edges.next());
                assertEquals(expected.source(), edges.edge().source());
                assertEquals(expected.destination(), edges.edge().destination());
                assertEquals(expected.properties(), edges.edge().properties());
            }
            assertFalse(edges.next());
        }
    }
}
