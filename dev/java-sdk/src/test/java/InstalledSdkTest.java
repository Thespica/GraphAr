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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.apache.graphar.io.parquet.ParquetPhysicalReader;
import org.apache.graphar.io.parquet.ParquetPhysicalWriter;
import org.apache.graphar.reader.EdgeCursor;
import org.apache.graphar.reader.GraphReader;
import org.apache.graphar.reader.VertexCursor;
import org.apache.graphar.storage.local.LocalStorage;
import org.apache.graphar.validator.DatasetValidator;
import org.apache.graphar.validator.ValidationReport;
import org.apache.graphar.writer.EdgeRecord;
import org.apache.graphar.writer.GraphWriter;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Uses only resolved artifacts. Optional input is a graph reserialized by the C++ library. */
public class InstalledSdkTest {
    @Rule public final TemporaryFolder directory = new TemporaryFolder();
    private final LocalStorage storage = new LocalStorage();
    private final ParquetPhysicalReader reader = new ParquetPhysicalReader(storage);

    private GraphReader openSample() throws Exception {
        URI uri = Path.of(System.getProperty("graphar.interop.input",
                "../../testing/ldbc_sample/parquet/ldbc_sample.graph.yml")).toUri();
        return GraphReader.open(uri, storage, reader);
    }

    @Test
    public void writesAndReopensFromInstalledArtifacts() throws Exception {
        GraphWriter writer = new GraphWriter(openSample().graphInfo(),
                directory.getRoot().toURI(), storage, new ParquetPhysicalWriter(storage));
        writer.writeVertices("person", List.of(
                Map.of("id", 933L, "firstName", "Mahinda"),
                Map.of("id", 934L, "firstName", "Lin")));
        writer.writeEdges("person", "knows", "person",
                List.of(new EdgeRecord(0, 1, Map.of("creationDate", "2025-01-01"))),
                GraphWriter.EdgeOrder.SORT_IN_MEMORY);
        URI output = writer.finish().graphUri();
        ValidationReport report = new DatasetValidator(storage, reader).validate(output);
        assertTrue(report.issues().toString(), report.isValid());
        GraphReader copy = GraphReader.open(output, storage, reader);
        try (VertexCursor vertices = copy.scanVertices("person", List.of("firstName"))) {
            assertEquals(2L, vertices.vertexCount());
            assertTrue(vertices.next());
            assertEquals(0L, vertices.id());
            assertEquals(Map.of("firstName", "Mahinda"), vertices.properties());
        }
        try (EdgeCursor edges = copy.edge("person", "knows", "person").neighbors(0)) {
            assertTrue(edges.next());
            assertEquals(1L, edges.edge().destination());
            assertFalse(edges.next());
        }
    }

    @Test
    public void readsLdbcWithoutFastFfiOrSpark() throws Exception {
        assertThrows(ClassNotFoundException.class, () -> Class.forName("com.alibaba.fastffi.FFI"));
        assertThrows(ClassNotFoundException.class, () -> Class.forName("org.apache.spark.SparkContext"));
        GraphReader graph = openSample();
        ValidationReport report = new DatasetValidator(storage, reader)
                .validate(graph.graphInfo(), graph.graphInfo().getBaseUri());
        assertTrue(report.issues().toString(), report.isValid());
        int neighbors = 0;
        try (EdgeCursor edges = graph.edge("person", "knows", "person").neighbors(297)) {
            while (edges.next()) {
                assertEquals(297, edges.edge().source());
                neighbors++;
            }
        }
        assertEquals(53, neighbors);
    }
}
