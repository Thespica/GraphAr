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
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.apache.graphar.info.GraphInfo;
import org.apache.graphar.info.Property;
import org.apache.graphar.info.PropertyGroup;
import org.apache.graphar.info.VertexInfo;
import org.apache.graphar.info.type.DataType;
import org.apache.graphar.info.type.FileType;
import org.apache.graphar.io.BatchCursor;
import org.apache.graphar.io.ColumnRef;
import org.apache.graphar.io.Filter;
import org.apache.graphar.io.Literal;
import org.apache.graphar.io.PhysicalReader;
import org.apache.graphar.io.PhysicalWriter;
import org.apache.graphar.io.Projection;
import org.apache.graphar.io.ReadCapability;
import org.apache.graphar.io.ReadRequest;
import org.apache.graphar.io.ReadResult;
import org.apache.graphar.io.RowRange;
import org.apache.graphar.io.csv.CsvPhysicalReader;
import org.apache.graphar.io.csv.CsvPhysicalWriter;
import org.apache.graphar.io.orc.OrcPhysicalReader;
import org.apache.graphar.io.orc.OrcPhysicalWriter;
import org.apache.graphar.layout.ChunkSchemas;
import org.apache.graphar.reader.EdgeCursor;
import org.apache.graphar.reader.GraphReader;
import org.apache.graphar.reader.VertexCursor;
import org.apache.graphar.storage.local.LocalStorage;
import org.apache.graphar.writer.EdgeRecord;
import org.apache.graphar.writer.GraphWriter;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class FormatCompatibilityTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();
    private final LocalStorage storage = new LocalStorage();

    @Test
    public void rejectsWrongBackendBeforeCreatingFiles() throws Exception {
        URI uri = Path.of("../../testing/ldbc_sample/csv/ldbc_sample.graph.yml").toUri();
        GraphInfo schema =
                GraphReader.open(uri, storage, new CsvPhysicalReader(storage)).graphInfo();
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new GraphWriter(
                                schema,
                                temporary.getRoot().toURI(),
                                storage,
                                FileType.CSV,
                                new OrcPhysicalWriter(storage)));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new GraphWriter(
                                schema,
                                temporary.getRoot().toURI(),
                                storage,
                                new OrcPhysicalWriter(storage)));
        assertEquals(0, temporary.getRoot().list().length);
    }

    @Test
    public void csvAppliesRangeBeforeResidualFilterAndLimit() throws Exception {
        verifyFilter(FileType.CSV, new CsvPhysicalReader(storage));
    }

    @Test
    public void orcReadsHiddenPredicateColumnBeforeProjecting() throws Exception {
        verifyFilter(FileType.ORC, new OrcPhysicalReader(storage));
    }

    private void verifyFilter(FileType format, PhysicalReader backend) throws Exception {
        URI root = Path.of("../../testing/ldbc_sample", format.toString()).toUri();
        GraphInfo graph =
                GraphReader.open(root.resolve("ldbc_sample.graph.yml"), storage, backend)
                        .graphInfo();
        VertexInfo person = graph.getVertexInfo("person");
        PropertyGroup names = person.getPropertyGroup("firstName");
        URI chunk = root.resolve(person.getPropertyGroupChunkUri(names, 0));
        ReadRequest request =
                ReadRequest.builder(chunk)
                        .inputSchema(ChunkSchemas.properties(names, true))
                        .projection(Projection.of(ColumnRef.of("firstName")))
                        .rowRange(new RowRange(1, 100))
                        .filters(List.of(Filter.equal(ColumnRef.of("gender"), Literal.of("male"))))
                        .limit(2)
                        .build();
        ReadResult result = backend.read(request);
        assertTrue(result.report().declined().contains(ReadCapability.FILTER));
        List<Object> values = new ArrayList<>();
        try (BatchCursor batches = result.cursor()) {
            while (batches.next()) {
                assertEquals(1, batches.batch().columnCount());
                for (int i = 0; i < batches.batch().rowCount(); i++)
                    values.add(batches.batch().column(0).getObject(i));
            }
        }
        assertEquals(List.of("Yacine", "Steve"), values);
    }

    @Test
    public void csv() throws Exception {
        canonical(FileType.CSV, new CsvPhysicalReader(storage), new CsvPhysicalWriter(storage));
    }

    @Test
    public void orc() throws Exception {
        canonical(FileType.ORC, new OrcPhysicalReader(storage), new OrcPhysicalWriter(storage));
    }

    private void canonical(FileType type, PhysicalReader physical, PhysicalWriter backend)
            throws Exception {
        URI input =
                Path.of("../../testing/ldbc_sample", type.toString(), "ldbc_sample.graph.yml")
                        .toUri();
        DatasetValidator validator = new DatasetValidator(storage, physical);
        ValidationReport original = validator.validate(input);
        assertTrue(original.issues().toString(), original.isValid());
        GraphReader graph = GraphReader.open(input, storage, physical);
        List<Map<String, Object>> users = new ArrayList<>();
        try (VertexCursor vertices = graph.scanVertices("person")) {
            while (vertices.next()) users.add(vertices.properties());
        }
        assertEquals(903, users.size());
        assertEquals(933L, users.get(0).get("id"));
        List<EdgeRecord> records = new ArrayList<>();
        try (EdgeCursor edges =
                graph.edge("person", "knows", "person").scanEdges(List.of("creationDate"))) {
            while (edges.next())
                records.add(
                        new EdgeRecord(
                                edges.edge().source(),
                                edges.edge().destination(),
                                edges.edge().properties()));
        }
        assertEquals(6626, records.size());
        URI output =
                Path.of(
                                System.getProperty(
                                        "graphar.interop." + type, temporary.getRoot().getPath()))
                        .toUri();
        GraphWriter writer = new GraphWriter(graph.graphInfo(), output, storage, type, backend);
        writer.writeVertices("person", users);
        writer.writeEdges(
                "person", "knows", "person", records, GraphWriter.EdgeOrder.SORT_IN_MEMORY);
        URI yaml = writer.finish().graphUri();
        ValidationReport report = validator.validate(yaml);
        assertTrue(report.issues().toString(), report.isValid());
        GraphReader copy = GraphReader.open(yaml, storage, physical);
        try (VertexCursor vertices = copy.scanVertices("person")) {
            for (Map<String, Object> expected : users) {
                assertTrue(vertices.next());
                assertEquals(expected, vertices.properties());
            }
            assertFalse(vertices.next());
        }
        try (EdgeCursor cursor =
                copy.edge("person", "knows", "person").edges(297, List.of("creationDate"))) {
            int count = 0;
            for (EdgeRecord edge : records) {
                if (edge.source() != 297) continue;
                assertTrue(cursor.next());
                assertEquals(edge.destination(), cursor.edge().destination());
                assertEquals(edge.properties(), cursor.edge().properties());
                count++;
            }
            assertEquals(53, count);
            assertFalse(cursor.next());
        }
    }

    @Test
    public void csvPreservesQuotedEmptyNullAndMultilineValues() throws Exception {
        specialValues(FileType.CSV, new CsvPhysicalReader(storage), new CsvPhysicalWriter(storage));
    }

    @Test
    public void orcPreservesListValuesAcrossBatches() throws Exception {
        specialValues(FileType.ORC, new OrcPhysicalReader(storage), new OrcPhysicalWriter(storage));
    }

    private void specialValues(FileType type, PhysicalReader reader, PhysicalWriter writer)
            throws Exception {
        List<Property> fields = new ArrayList<>();
        fields.add(new Property("text", DataType.STRING, false, true));
        if (type == FileType.ORC)
            fields.add(new Property("items", DataType.listOf(DataType.INT32), false, true));
        VertexInfo person =
                new VertexInfo(
                        "person",
                        5000,
                        List.of(new PropertyGroup(fields, type, "props/")),
                        "vertex/person/",
                        "gar/v1");
        GraphInfo graph = new GraphInfo("values", List.of(person), List.of(), "", "gar/v1");
        List<Map<String, Object>> input = new ArrayList<>();
        for (int i = 0; i < 1026; i++) {
            Map<String, Object> row = new java.util.HashMap<>();
            row.put("text", i % 3 == 0 ? null : i % 3 == 1 ? "" : "a,\"b\"\n雪");
            if (type == FileType.ORC)
                row.put(
                        "items",
                        i % 3 == 0 ? null : i % 3 == 1 ? List.of() : Arrays.asList(i, null, 3));
            input.add(row);
        }
        GraphWriter output =
                new GraphWriter(graph, temporary.getRoot().toURI(), storage, type, writer);
        output.writeVertices("person", input);
        GraphReader result = GraphReader.open(output.finish().graphUri(), storage, reader);
        try (VertexCursor cursor = result.scanVertices("person")) {
            for (Map<String, Object> expected : input) {
                assertTrue(cursor.next());
                assertEquals(expected, cursor.properties());
            }
            assertFalse(cursor.next());
        }
    }
}
