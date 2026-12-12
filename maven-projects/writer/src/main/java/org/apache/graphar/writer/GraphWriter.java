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

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.apache.graphar.info.EdgeInfo;
import org.apache.graphar.info.GraphInfo;
import org.apache.graphar.info.PropertyGroup;
import org.apache.graphar.info.VertexInfo;
import org.apache.graphar.info.type.AdjListType;
import org.apache.graphar.info.type.FileType;
import org.apache.graphar.io.PhysicalWriter;
import org.apache.graphar.layout.ControlFiles;
import org.apache.graphar.storage.PositionOutput;
import org.apache.graphar.storage.Storage;

/**
 * Creates a GraphAr v1 dataset in a fresh output directory. Vertex rows are assigned consecutive
 * internal IDs per type, starting at zero. The graph YAML is created last by {@link #finish()}. A
 * failed operation permanently closes this writer. Unpublished chunks may remain in the output
 * directory. Writes never replace existing objects.
 */
public final class GraphWriter {
    /** Vertex input key for a collection of labels declared by the vertex type. */
    public static final String LABELS = ":LABEL";

    /** Choose streaming input order or explicit in-memory sorting for arbitrary input. */
    public enum EdgeOrder {
        /**
         * One layout. Input must be grouped by partition and ordered by the aligned ID if ordered.
         */
        PRESORTED,
        /** Buffer all records of this edge type and sort a copy for each declared layout. */
        SORT_IN_MEMORY
    }

    private final GraphInfo graph;
    private final URI root;
    private final URI graphUri;
    private final Storage storage;
    private final ChunkWriter chunks;
    private final Map<String, Long> vertices = new LinkedHashMap<>();
    private final Map<String, Long> edges = new LinkedHashMap<>();
    private boolean closed;

    /**
     * Creates a dataset using a physical writer which declares its GraphAr file type.
     *
     * @param schema vertex, edge and chunk definitions
     * @param directory new dataset directory with an absolute URI
     * @param storage storage used for metadata and count files
     * @param writer physical writer for payloads on the same storage
     * @throws IOException if the graph already exists or its path cannot be checked
     */
    public GraphWriter(GraphInfo schema, URI directory, Storage storage, PhysicalWriter writer)
            throws IOException {
        this(
                schema,
                directory,
                storage,
                writer.formatName()
                        .map(FileType::fromString)
                        .orElseThrow(
                                () ->
                                        new IllegalArgumentException(
                                                "Specify a file type for this writer")),
                writer);
    }

    /**
     * Uses the vertex and edge definitions of a schema. The output directory replaces the old graph
     * prefix. Chunk sizes, file format and adjacency layouts come from the schema.
     *
     * @param format file type implemented by the supplied physical writer
     * @param schema vertex, edge and chunk definitions
     * @param directory new dataset directory with an absolute URI
     * @param storage storage used for metadata and count files
     * @param writer physical writer for payloads on the same storage
     * @throws IOException if the graph already exists or its path cannot be checked
     */
    public GraphWriter(
            GraphInfo schema,
            URI directory,
            Storage storage,
            FileType format,
            PhysicalWriter writer)
            throws IOException {
        this.storage = Objects.requireNonNull(storage);
        this.root = OutputLayout.directory(directory);
        Objects.requireNonNull(writer)
                .formatName()
                .ifPresent(
                        name -> {
                            if (!name.equals(format.toString()))
                                throw new IllegalArgumentException(
                                        "Writer produces " + name + " but requested " + format);
                        });
        this.graph = OutputLayout.prepare(schema, format);
        this.graphUri = root.resolve(graph.getName() + ".graph.yml");
        this.chunks = new ChunkWriter(root, writer);
        if (storage.exists(graphUri)) throw new IOException("Graph already exists: " + graphUri);
    }

    /**
     * Writes a vertex type once. Omitted nullable properties become null.
     *
     * @param type declared vertex type
     * @param records property maps in internal ID order, optionally including {@link #LABELS}
     * @throws IOException if a chunk or count cannot be written
     */
    public void writeVertices(String type, Iterable<? extends Map<String, ?>> records)
            throws IOException {
        requireOpen();
        try {
            VertexInfo info = graph.getVertexInfo(type);
            if (vertices.containsKey(type))
                throw new IllegalStateException("Already wrote " + type);
            long count = 0;
            List<Map<String, ?>> pending = new ArrayList<>();
            for (Map<String, ?> row : records) {
                for (String name : row.keySet()) {
                    if (LABELS.equals(name) && !info.getLabels().isEmpty()) continue;
                    if (!info.hasProperty(name))
                        throw new IllegalArgumentException("Undeclared vertex property: " + name);
                }
                Map<String, Object> copy = new LinkedHashMap<>(row);
                if (!info.getLabels().isEmpty()) {
                    Object value = copy.getOrDefault(LABELS, Set.of());
                    if (!(value instanceof Collection<?>)
                            || !info.getLabels().containsAll((Collection<?>) value))
                        throw new IllegalArgumentException(
                                "Expected a collection of declared labels for " + type);
                    copy.put(LABELS, Set.copyOf((Collection<?>) value));
                }
                pending.add(copy);
                count = Math.incrementExact(count);
                if (pending.size() == info.getChunkSize()) {
                    writeVertexChunk(info, count - pending.size(), pending);
                    pending.clear();
                }
            }
            if (!pending.isEmpty()) writeVertexChunk(info, count - pending.size(), pending);
            ControlFiles.writeCount(storage, root.resolve(info.getVerticesNumFileUri()), count);
            vertices.put(type, count);
        } catch (IOException | RuntimeException ex) {
            closed = true;
            throw ex;
        }
    }

    private void writeVertexChunk(VertexInfo info, long start, List<Map<String, ?>> rows)
            throws IOException {
        long chunk = start / info.getChunkSize();
        if (!info.getLabels().isEmpty()) chunks.labels(info, chunk, rows);
        for (PropertyGroup group : info.getPropertyGroups()) {
            chunks.vertices(info.getPropertyGroupChunkUri(group, chunk), group, start, rows);
        }
    }

    /**
     * Streams an already ordered edge type into its single declared layout.
     *
     * @param src source vertex type
     * @param type edge type
     * @param dst destination vertex type
     * @param records edges referencing internal vertex IDs
     * @throws IOException if a chunk or count cannot be written
     */
    public void writeEdges(String src, String type, String dst, Iterable<EdgeRecord> records)
            throws IOException {
        writeEdges(src, type, dst, records, EdgeOrder.PRESORTED);
    }

    /**
     * Writes one edge type after both endpoint types have been written.
     *
     * @param src source vertex type
     * @param type edge type
     * @param dst destination vertex type
     * @param records edges referencing internal vertex IDs
     * @param order input ordering and memory policy
     * @throws IOException if a chunk or count cannot be written
     */
    public void writeEdges(
            String src, String type, String dst, Iterable<EdgeRecord> records, EdgeOrder order)
            throws IOException {
        requireOpen();
        try {
            Objects.requireNonNull(order);
            EdgeInfo info = graph.getEdgeInfo(src, type, dst);
            if (edges.containsKey(info.getConcat()))
                throw new IllegalStateException("Already wrote " + info.getConcat());
            if (!vertices.containsKey(src) || !vertices.containsKey(dst)) {
                throw new IllegalStateException(
                        "Write both endpoint types before " + info.getConcat());
            }
            List<EdgeRecord> buffered = null;
            if (order == EdgeOrder.SORT_IN_MEMORY) {
                buffered = new ArrayList<>();
                records.forEach(buffered::add);
            } else if (info.getAdjacentLists().size() != 1) {
                throw new IllegalArgumentException("Multiple layouts require SORT_IN_MEMORY");
            }
            for (AdjListType layout : info.getAdjacentLists().keySet()) {
                Iterable<EdgeRecord> input = records;
                if (buffered != null) {
                    List<EdgeRecord> sorted = new ArrayList<>(buffered);
                    sorted.sort(
                            Comparator.comparingLong(
                                    "src".equals(layout.getAlignedBy())
                                            ? EdgeRecord::source
                                            : EdgeRecord::destination));
                    input = sorted;
                }
                long count =
                        new EdgePartitions(
                                        info,
                                        layout,
                                        vertices.get(src),
                                        vertices.get(dst),
                                        root,
                                        storage,
                                        chunks)
                                .write(input.iterator());
                edges.put(info.getConcat(), count);
            }
        } catch (IOException | RuntimeException ex) {
            closed = true;
            throw ex;
        }
    }

    /**
     * Publishes metadata only once, after all declared types have been supplied, including empty
     * ones.
     *
     * @return the graph URI and physical and logical counts
     * @throws IOException if the metadata cannot be written
     */
    public WriteStatistics finish() throws IOException {
        requireOpen();
        closed = true;
        if (vertices.size() != graph.getVertexInfoNum() || edges.size() != graph.getEdgeInfoNum())
            throw new IllegalStateException("Every declared vertex and edge type must be written");
        for (VertexInfo vertex : graph.getVertexInfos())
            yaml(root.resolve(graph.getStoreUri(vertex)), vertex.dump());
        for (EdgeInfo edge : graph.getEdgeInfos())
            yaml(root.resolve(graph.getStoreUri(edge)), edge.dump());
        yaml(graphUri, graph.dump());
        return new WriteStatistics(graphUri, vertices, edges, chunks.chunks());
    }

    private void yaml(URI uri, String content) throws IOException {
        try (PositionOutput out = storage.outputFile(uri).create()) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void requireOpen() {
        if (closed) throw new IllegalStateException("The graph writer is closed");
    }
}
