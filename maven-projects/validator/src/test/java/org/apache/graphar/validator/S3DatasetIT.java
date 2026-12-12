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
import static org.junit.Assert.assertTrue;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.graphar.info.GraphInfo;
import org.apache.graphar.info.loader.impl.LocalFileSystemStringGraphInfoLoader;
import org.apache.graphar.info.type.FileType;
import org.apache.graphar.io.PhysicalReader;
import org.apache.graphar.io.PhysicalWriter;
import org.apache.graphar.io.csv.CsvPhysicalReader;
import org.apache.graphar.io.csv.CsvPhysicalWriter;
import org.apache.graphar.io.orc.OrcPhysicalReader;
import org.apache.graphar.io.orc.OrcPhysicalWriter;
import org.apache.graphar.io.parquet.ParquetPhysicalReader;
import org.apache.graphar.io.parquet.ParquetPhysicalWriter;
import org.apache.graphar.reader.EdgeCursor;
import org.apache.graphar.reader.GraphReader;
import org.apache.graphar.storage.s3.S3Storage;
import org.apache.graphar.writer.EdgeRecord;
import org.apache.graphar.writer.GraphWriter;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;

/** Opt-in end-to-end test against an explicitly supplied S3-compatible test server. */
public class S3DatasetIT {
    @Rule public final TemporaryFolder staging = new TemporaryFolder();

    @Test
    public void allBackendsUseStorageForMetadataAndPayloads() throws Exception {
        String endpoint = System.getenv("GRAPHAR_MINIO_ENDPOINT");
        Assume.assumeNotNull(endpoint);
        String bucket = "graphar-it-" + UUID.randomUUID();
        AwsBasicCredentials credentials =
                AwsBasicCredentials.create(
                        System.getenv().getOrDefault("GRAPHAR_MINIO_ACCESS_KEY", "minioadmin"),
                        System.getenv().getOrDefault("GRAPHAR_MINIO_SECRET_KEY", "minioadmin"));
        try (S3Client client =
                S3Client.builder()
                        .region(Region.US_EAST_1)
                        .endpointOverride(URI.create(endpoint))
                        .forcePathStyle(true)
                        .credentialsProvider(StaticCredentialsProvider.create(credentials))
                        .build()) {
            client.createBucket(request -> request.bucket(bucket));
            try {
                S3Storage storage = new S3Storage(client, staging.getRoot().toPath());
                URI root = URI.create("s3://" + bucket + "/");
                verify(
                        storage,
                        root,
                        FileType.CSV,
                        new CsvPhysicalReader(storage),
                        new CsvPhysicalWriter(storage));
                verify(
                        storage,
                        root,
                        FileType.ORC,
                        new OrcPhysicalReader(storage),
                        new OrcPhysicalWriter(storage));
                verify(
                        storage,
                        root,
                        FileType.PARQUET,
                        new ParquetPhysicalReader(storage),
                        new ParquetPhysicalWriter(storage));
            } finally {
                for (S3Object object :
                        client.listObjectsV2Paginator(r -> r.bucket(bucket)).contents()) {
                    client.deleteObject(r -> r.bucket(bucket).key(object.key()));
                }
                client.deleteBucket(r -> r.bucket(bucket));
            }
        }
    }

    private static void verify(
            S3Storage storage,
            URI root,
            FileType format,
            PhysicalReader reader,
            PhysicalWriter backend)
            throws Exception {
        URI schema =
                Path.of("../../testing/ldbc_sample", format.toString(), "ldbc_sample.graph.yml")
                        .toUri();
        GraphInfo graph = new LocalFileSystemStringGraphInfoLoader().loadGraphInfo(schema);
        GraphWriter out = new GraphWriter(graph, root.resolve(format + "/"), storage, backend);
        out.writeVertices(
                "person", List.of(Map.of("id", 10L, "firstName", "Jane"), Map.of("id", 11L)));
        out.writeEdges(
                "person",
                "knows",
                "person",
                List.of(new EdgeRecord(1, 0, Map.of("creationDate", "today"))),
                GraphWriter.EdgeOrder.SORT_IN_MEMORY);
        URI yaml = out.finish().graphUri();
        ValidationReport report = new DatasetValidator(storage, reader).validate(yaml);
        assertTrue(report.issues().toString(), report.isValid());
        GraphReader in = GraphReader.open(yaml, storage, reader);
        try (EdgeCursor edges =
                in.edge("person", "knows", "person").edges(1, List.of("creationDate"))) {
            assertTrue(edges.next());
            assertEquals(0, edges.edge().destination());
            assertEquals("today", edges.edge().properties().get("creationDate"));
            assertFalse(edges.next());
        }
    }
}
