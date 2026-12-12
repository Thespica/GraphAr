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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;
import org.apache.graphar.info.loader.impl.LocalFileSystemStringGraphInfoLoader;
import org.apache.graphar.io.RowRange;
import org.apache.graphar.io.parquet.ParquetPhysicalReader;
import org.apache.graphar.storage.local.LocalStorage;
import org.junit.Test;

public class VertexCursorTest {
    private final LocalStorage storage = new LocalStorage();
    private final CapturingPhysicalReader physical =
            new CapturingPhysicalReader(new ParquetPhysicalReader(storage));

    private GraphReader graph() throws Exception {
        return GraphReader.open(
                GraphReaderFixtureTest.FIXTURE.resolve("ldbc_sample.graph.yml").toUri(),
                new LocalFileSystemStringGraphInfoLoader(),
                storage,
                physical);
    }

    @Test
    public void projectsOneGroupAndTheLastPartialChunk() throws Exception {
        try (VertexCursor vertices = graph().scanVertices("person", List.of("firstName"))) {
            assertTrue(physical.requests.isEmpty());
            assertThrows(IllegalStateException.class, vertices::id);
            long n = 0;
            while (vertices.next()) {
                assertEquals(n++, vertices.id());
                if (vertices.id() == 0)
                    assertEquals(Map.of("firstName", "Mahinda"), vertices.properties());
            }
            assertEquals(903, n);
            assertEquals(10, physical.requests.size());
            assertThrows(IllegalStateException.class, vertices::properties);
            GraphReaderFixtureTest.assertRequest(
                    physical.requests.get(9),
                    GraphReaderFixtureTest.FIXTURE,
                    "vertex/person/firstName_lastName_gender/chunk9",
                    List.of("firstName"),
                    new RowRange(0, 3));
        }
    }

    @Test
    public void joinsPropertiesByPositionAndClosesEarly() throws Exception {
        try (VertexCursor vertices = graph().scanVertices("person")) {
            assertTrue(vertices.next());
            assertEquals(
                    Map.of(
                            "id",
                            933L,
                            "firstName",
                            "Mahinda",
                            "lastName",
                            "Perera",
                            "gender",
                            "male"),
                    vertices.properties());
            assertEquals(2, physical.requests.size());
        }
    }

    @Test
    public void idsNeedNoPropertyChunks() throws Exception {
        GraphReader graph = graph();
        assertThrows(
                IllegalArgumentException.class,
                () -> graph.scanVertices("person", List.of("missing")));
        try (VertexCursor vertices = graph.scanVertices("person", List.of())) {
            assertEquals(903, vertices.vertexCount());
            assertTrue(vertices.next());
            assertTrue(vertices.properties().isEmpty());
            assertTrue(physical.requests.isEmpty());
        }
    }
}
