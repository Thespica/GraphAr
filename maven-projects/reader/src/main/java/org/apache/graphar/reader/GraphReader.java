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

import java.io.IOException;
import java.net.URI;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import org.apache.graphar.core.ChunkMath;
import org.apache.graphar.core.ChunkRange;
import org.apache.graphar.info.GraphInfo;
import org.apache.graphar.info.VertexInfo;
import org.apache.graphar.info.loader.GraphInfoLoader;
import org.apache.graphar.info.type.AdjListType;
import org.apache.graphar.io.PhysicalReader;
import org.apache.graphar.layout.ControlFiles;
import org.apache.graphar.layout.StorageGraphInfoLoader;
import org.apache.graphar.storage.Storage;

/**
 * Entry point for reading vertices, topology and edge properties of a GraphAr dataset without JNI.
 * Metadata comes from {@code graphar-info}, chunk arithmetic from {@code graphar-core}, GraphAr
 * control files from a {@link Storage}, and every data chunk from a format-specific {@link
 * PhysicalReader}.
 */
public final class GraphReader {
    private final GraphInfo graphInfo;
    private final URI datasetRoot;
    private final Storage storage;
    private final PhysicalReader physicalReader;

    /**
     * Opens a graph whose metadata is already loaded.
     *
     * @param graphInfo the graph metadata
     * @param datasetRoot the directory that relative chunk paths resolve against
     * @param storage the storage that holds the GraphAr control files
     * @param physicalReader the reader for adjacency, offset and edge property chunks
     */
    public GraphReader(
            GraphInfo graphInfo, URI datasetRoot, Storage storage, PhysicalReader physicalReader) {
        this.graphInfo = Objects.requireNonNull(graphInfo, "Graph info cannot be null.");
        this.datasetRoot = DatasetUris.directory(datasetRoot);
        this.storage = Objects.requireNonNull(storage, "Storage cannot be null.");
        this.physicalReader =
                Objects.requireNonNull(physicalReader, "Physical reader cannot be null.");
    }

    /**
     * Opens the graph using the same local or remote storage for metadata and data files.
     *
     * @param uri graph YAML URI
     * @param storage storage used for metadata and counts
     * @param reader physical reader for payload files
     * @return the opened graph
     * @throws IOException if the metadata cannot be read
     */
    public static GraphReader open(URI uri, Storage storage, PhysicalReader reader)
            throws IOException {
        return open(uri, new StorageGraphInfoLoader(storage), storage, reader);
    }

    /**
     * Loads graph metadata and opens the graph rooted at its declared base URI.
     *
     * @param graphYamlUri the graph YAML file
     * @param loader the metadata loader
     * @param storage the storage that holds the GraphAr control files
     * @param physicalReader the reader for adjacency, offset and edge property chunks
     * @return the opened graph
     * @throws IOException if the metadata cannot be loaded
     */
    public static GraphReader open(
            URI graphYamlUri,
            GraphInfoLoader loader,
            Storage storage,
            PhysicalReader physicalReader)
            throws IOException {
        Objects.requireNonNull(graphYamlUri, "Graph YAML URI cannot be null.");
        GraphInfo loaded =
                Objects.requireNonNull(loader, "Graph info loader cannot be null.")
                        .loadGraphInfo(graphYamlUri);
        return new GraphReader(loaded, loaded.getBaseUri(), storage, physicalReader);
    }

    /**
     * Returns the metadata that defines this graph.
     *
     * @return the graph metadata
     */
    public GraphInfo graphInfo() {
        return graphInfo;
    }

    /**
     * Divides a vertex type into consecutive ranges of whole vertex chunks. Planning reads only the
     * vertex count. Each range can be scanned independently on the same immutable dataset.
     *
     * @param type declared vertex type
     * @param maxSplits positive upper bound on the number of ranges
     * @return disjoint ranges in ID order, or an empty list for an empty vertex type
     * @throws IllegalArgumentException if maxSplits is not positive
     * @throws IOException if the vertex count cannot be read
     */
    public List<ChunkRange> vertexSplits(String type, int maxSplits) throws IOException {
        VertexInfo info = graphInfo.getVertexInfo(type);
        return new ScanSplits(
                ChunkMath.chunkCount(vertexCount(info), info.getChunkSize()), maxSplits);
    }

    private long vertexCount(VertexInfo info) throws IOException {
        if (info.getChunkSize() <= 0)
            throw new IllegalArgumentException("Invalid vertex chunk size");
        return ControlFiles.readNonNegativeLong(
                storage, datasetRoot.resolve(info.getVerticesNumFileUri()));
    }

    /**
     * Scans every declared property of a vertex type, in internal ID order.
     *
     * @param type declared vertex type
     * @return a cursor positioned before the first vertex
     * @throws IOException if the vertex count cannot be read
     */
    public VertexCursor scanVertices(String type) throws IOException {
        return scanVertices(
                type,
                graphInfo.getVertexInfo(type).getPropertyGroups().stream()
                        .flatMap(group -> group.getPropertyList().stream())
                        .map(property -> property.getName())
                        .collect(Collectors.toList()),
                true);
    }

    /**
     * Scans selected vertex properties. An empty projection visits IDs without opening payloads.
     *
     * @param type declared vertex type
     * @param properties property names to read, possibly empty
     * @return a cursor positioned before the first vertex
     * @throws IOException if the vertex count cannot be read
     */
    public VertexCursor scanVertices(String type, Collection<String> properties)
            throws IOException {
        return scanVertices(type, properties, false);
    }

    /**
     * Selects vertex properties and optionally reads the row-aligned label matrix.
     *
     * @param type declared vertex type
     * @param properties property names to read, possibly empty
     * @param includeLabels whether to open the label chunks
     * @return a cursor positioned before the first vertex
     * @throws IOException if the vertex count cannot be read
     */
    public VertexCursor scanVertices(
            String type, Collection<String> properties, boolean includeLabels) throws IOException {
        return openVertices(type, null, properties, includeLabels);
    }

    /**
     * Scans selected properties in a range from {@link #vertexSplits}. Internal IDs keep their
     * original values. An empty projection reads only IDs.
     *
     * @param type declared vertex type
     * @param chunks half-open range of vertex chunk indexes
     * @param properties property names to read, possibly empty
     * @return an independent cursor over the selected chunks
     * @throws IllegalArgumentException if the range exceeds the declared chunk count
     * @throws IOException if the vertex count cannot be read
     */
    public VertexCursor scanVertices(String type, ChunkRange chunks, Collection<String> properties)
            throws IOException {
        return scanVertices(type, chunks, properties, false);
    }

    /**
     * Reads a range of vertex chunks with optional row-aligned labels.
     *
     * @param type declared vertex type
     * @param chunks half-open range of vertex chunk indexes
     * @param properties property names to read, possibly empty
     * @param includeLabels whether to open the label chunks
     * @return an independent cursor over the selected chunks
     * @throws IllegalArgumentException if the range exceeds the declared chunk count
     * @throws IOException if the vertex count cannot be read
     */
    public VertexCursor scanVertices(
            String type, ChunkRange chunks, Collection<String> properties, boolean includeLabels)
            throws IOException {
        return openVertices(type, Objects.requireNonNull(chunks), properties, includeLabels);
    }

    private VertexCursor openVertices(
            String type, ChunkRange chunks, Collection<String> properties, boolean includeLabels)
            throws IOException {
        VertexInfo info = graphInfo.getVertexInfo(type);
        List<PropertySelection> selections =
                PropertySelection.select(info.getPropertyGroups(), properties);
        long count = vertexCount(info);
        return new VertexCursor(
                info, selections, includeLabels, datasetRoot, physicalReader, count, chunks);
    }

    /**
     * Opens the {@code ordered_by_source} adjacency of one declared edge type.
     *
     * @param srcType the source vertex type
     * @param edgeType the edge type
     * @param dstType the destination vertex type
     * @return the edge reader
     */
    public OrderedSourceEdgeReader edge(String srcType, String edgeType, String dstType) {
        return new OrderedSourceEdgeReader(
                graphInfo.getEdgeInfo(srcType, edgeType, dstType),
                datasetRoot,
                storage,
                physicalReader);
    }

    /**
     * Opens any declared source- or destination-aligned adjacency layout.
     *
     * @param srcType source vertex type
     * @param edgeType edge type
     * @param dstType destination vertex type
     * @param layout declared adjacency layout
     * @return a reader aligned with the requested endpoint
     */
    public EdgeReader edge(String srcType, String edgeType, String dstType, AdjListType layout) {
        return new EdgeReader(
                graphInfo.getEdgeInfo(srcType, edgeType, dstType),
                layout,
                datasetRoot,
                storage,
                physicalReader);
    }
}
