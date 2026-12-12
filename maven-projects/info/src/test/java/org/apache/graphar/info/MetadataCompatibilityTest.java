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

package org.apache.graphar.info;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.apache.graphar.info.loader.impl.LocalFileSystemStringGraphInfoLoader;
import org.apache.graphar.info.saver.impl.LocalFileSystemYamlGraphSaver;
import org.apache.graphar.info.type.DataType;
import org.apache.graphar.info.type.FileType;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Shared semantic expectations with the C++ oracle in dev/java-sdk/native_roundtrip.py. */
public class MetadataCompatibilityTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();
    private final LocalFileSystemStringGraphInfoLoader loader =
            new LocalFileSystemStringGraphInfoLoader();

    @Test
    public void portableMetadataSurvivesLoadAndSave() throws Exception {
        URI source =
                Path.of(
                                System.getProperty(
                                        "graphar.metadata.input",
                                        "src/test/resources/compatibility/metadata.graph.yml"))
                        .toUri();
        GraphInfo graph = loader.loadGraphInfo(source);
        verify(graph);
        // Keep the reference fixture immutable, even when it was loaded with absolute store URIs.
        GraphInfo portable =
                new GraphInfo(
                        graph.getName(),
                        graph.getVertexInfos(),
                        graph.getEdgeInfos(),
                        "",
                        graph.getVersion().toString(),
                        graph.getLabels(),
                        graph.getExtraInfo());
        URI output =
                Path.of(
                                System.getProperty(
                                        "graphar.metadata.output",
                                        temporary
                                                .getRoot()
                                                .toPath()
                                                .resolve("graph 数据/metadata.graph.yml")
                                                .toString()))
                        .toUri();
        new LocalFileSystemYamlGraphSaver().save(output, portable);
        verify(loader.loadGraphInfo(output));
    }

    private static void verify(GraphInfo graph) {
        assertTrue(graph.isValidated());
        assertEquals("metadata", graph.getName());
        assertEquals(List.of("customer", "supplier"), graph.getLabels());
        assertEquals(Map.of("source", "fixture"), graph.getExtraInfo());
        VertexInfo person = graph.getVertexInfo("person");
        assertEquals(graph.getLabels(), person.getLabels());
        assertEquals(100, person.getChunkSize());
        assertTrue(person.isPrimaryKey("id"));
        assertFalse(person.isNullableKey("id"));
        assertFalse(person.isNullableKey("score"));
        assertTrue(person.isNullableKey("tags"));
        assertEquals(DataType.listOf(DataType.STRING), person.getPropertyType("tags"));
        assertEquals(FileType.CSV, person.getPropertyGroup("id").getFileType());
        assertEquals(FileType.PARQUET, person.getPropertyGroup("tags").getFileType());
        assertEquals(FileType.ORC, person.getPropertyGroup("score").getFileType());
    }
}
