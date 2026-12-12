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
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.graphar.info.loader.ReaderGraphInfoLoader;
import org.apache.graphar.info.loader.StreamGraphInfoLoader;
import org.apache.graphar.info.loader.impl.LocalFileSystemStringGraphInfoLoader;
import org.apache.graphar.info.saver.BaseGraphInfoSaver;
import org.apache.graphar.info.saver.impl.LocalFileSystemYamlGraphSaver;
import org.apache.graphar.info.type.DataType;
import org.apache.graphar.info.type.FileType;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class MetadataRegressionTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();
    private static final URI GRAPH = URI.create("graph.yml");
    private static final String EMPTY = "name: example\nversion: gar/v1\n";

    private static PropertyGroup group(String name) {
        return new PropertyGroup(
                List.of(new Property(name, DataType.STRING, false, true)), FileType.PARQUET, name);
    }

    private static VertexInfo.VertexInfoBuilder builder() {
        return VertexInfo.builder()
                .type("person")
                .baseUri("vertex/person")
                .chunkSize(10)
                .version("gar/v1");
    }

    @Test
    public void savingLoadedGraphKeepsRelativeChildrenAndLeavesSourceUntouched() throws Exception {
        Path source = temp.newFolder("source").toPath();
        Path copy = temp.newFolder("copy").toPath();
        Path fixture = Path.of("src/test/resources/compatibility");
        String name = "metadata.graph.yml";
        String child = "person.vertex.yml";
        Files.copy(fixture.resolve(name), source.resolve(name));
        Files.copy(fixture.resolve(child), source.resolve(child));
        String before = Files.readString(source.resolve(child));
        LocalFileSystemStringGraphInfoLoader loader = new LocalFileSystemStringGraphInfoLoader();
        // Use absolute filesystem paths with no scheme to isolate child path handling.
        GraphInfo graph =
                loader.loadGraphInfo(new URI(null, null, source.resolve(name).toString(), null));
        new LocalFileSystemYamlGraphSaver()
                .save(new URI(null, null, copy.resolve(name).toString(), null), graph);
        assertTrue(
                "Saving a copy must preserve the source YAML",
                before.equals(Files.readString(source.resolve(child))));
        assertTrue(Files.isRegularFile(copy.resolve(child)));
        assertEquals(
                graph.getLabels(), loader.loadGraphInfo(copy.resolve(name).toUri()).getLabels());
    }

    @Test
    public void appendingPropertyPreservesDeclaredColumnOrder() {
        Property id = new Property("id", DataType.INT64, true, false);
        Property name = new Property("name", DataType.STRING, false, true);
        Property score = new Property("score", DataType.DOUBLE, false, true);
        for (List<Property> original : List.of(List.of(id, name), List.of(name, id))) {
            PropertyGroup initial = new PropertyGroup(original, FileType.CSV, "fields/");
            PropertyGroup appended = initial.addPropertyAsNew(score).orElseThrow();
            assertEquals(
                    List.of(original.get(0), original.get(1), score), appended.getPropertyList());
        }
    }

    @Test
    public void treatsPrefixesAsDirectories() {
        PropertyGroup group = group("name");
        VertexInfo person = builder().addPropertyGroup(group).build();
        assertEquals(
                URI.create("vertex/person/name/chunk1"), person.getPropertyGroupChunkUri(group, 1));
        assertEquals(URI.create("vertex/person/vertex_count"), person.getVerticesNumFileUri());
        assertEquals(
                URI.create("vertex_count"), builder().baseUri("").build().getVerticesNumFileUri());
    }

    @Test
    public void builderKeepsEachAddedGroup() {
        VertexInfo.VertexInfoBuilder builder =
                builder()
                        .propertyGroups(new PropertyGroups(List.of(group("id"))))
                        .addPropertyGroup(group("name"))
                        .addPropertyGroup(group("age"));
        assertEquals(3, builder.build().getPropertyGroupNum());
        assertEquals(3, builder.build().getPropertyGroupNum());
    }

    @Test
    public void builderAllowsTypesWithoutProperties() {
        assertTrue(builder().build().getPropertyGroups().isEmpty());
    }

    @Test
    public void builtLabelsAreIndependentOfLaterAdditions() {
        VertexInfo.VertexInfoBuilder builder = builder().addLabel("customer");
        VertexInfo first = builder.build();
        builder.addLabel("supplier");
        assertEquals(List.of("customer"), first.getLabels());
    }

    @Test
    public void streamLoaderClosesInput() throws Exception {
        AtomicBoolean closed = new AtomicBoolean();
        StreamGraphInfoLoader loader =
                new StreamGraphInfoLoader() {
                    @Override
                    public ByteArrayInputStream readYaml(URI uri) {
                        return new ByteArrayInputStream(EMPTY.getBytes(StandardCharsets.UTF_8)) {
                            @Override
                            public void close() throws IOException {
                                closed.set(true);
                                super.close();
                            }
                        };
                    }
                };
        loader.loadGraphInfo(GRAPH);
        assertTrue(closed.get());
    }

    @Test
    public void readerLoaderClosesMalformedInput() {
        AtomicBoolean closed = new AtomicBoolean();
        ReaderGraphInfoLoader loader =
                new ReaderGraphInfoLoader() {
                    @Override
                    public StringReader readYaml(URI uri) {
                        return new StringReader("name: [") {
                            @Override
                            public void close() {
                                closed.set(true);
                                super.close();
                            }
                        };
                    }
                };
        assertThrows(RuntimeException.class, () -> loader.loadGraphInfo(GRAPH));
        assertTrue(closed.get());
    }

    @Test
    public void saverClosesFailedOutput() {
        AtomicBoolean closed = new AtomicBoolean();
        BaseGraphInfoSaver saver =
                new BaseGraphInfoSaver() {
                    @Override
                    public StringWriter writeYaml(URI uri) {
                        return new StringWriter() {
                            @Override
                            public void close() {
                                closed.set(true);
                            }
                        };
                    }
                };
        VertexInfo invalid = new VertexInfo("person", 0, List.of(), "person/", "gar/v1");
        assertThrows(IllegalStateException.class, () -> saver.save(GRAPH, invalid));
        assertTrue(closed.get());
    }
}
