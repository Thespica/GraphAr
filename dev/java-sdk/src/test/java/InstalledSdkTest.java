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
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.net.URI;
import java.nio.file.Path;
import org.apache.graphar.info.loader.impl.LocalFileSystemStringGraphInfoLoader;
import org.apache.graphar.io.parquet.ParquetPhysicalReader;
import org.apache.graphar.reader.EdgeCursor;
import org.apache.graphar.reader.GraphReader;
import org.apache.graphar.storage.local.LocalStorage;
import org.apache.graphar.validator.DatasetValidator;
import org.apache.graphar.validator.ValidationReport;
import org.apache.graphar.writer.GraphWriter;
import org.junit.Test;

/** Uses only resolved artifacts. Optional input is a graph reserialized by the C++ library. */
public class InstalledSdkTest {
    @Test
    public void readsLdbcWithoutFastFfiOrSpark() throws Exception {
        assertThrows(ClassNotFoundException.class, () -> Class.forName("com.alibaba.fastffi.FFI"));
        assertThrows(ClassNotFoundException.class, () -> Class.forName("org.apache.spark.SparkContext"));
        assertEquals("GraphWriter", GraphWriter.class.getSimpleName());
        URI uri = Path.of(System.getProperty("graphar.interop.input",
                "../../testing/ldbc_sample/parquet/ldbc_sample.graph.yml")).toUri();
        LocalStorage storage = new LocalStorage();
        ParquetPhysicalReader reader = new ParquetPhysicalReader(storage);
        GraphReader graph = GraphReader.open(uri, new LocalFileSystemStringGraphInfoLoader(), storage, reader);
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
