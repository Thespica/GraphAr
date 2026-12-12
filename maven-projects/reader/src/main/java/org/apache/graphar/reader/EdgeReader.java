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
import org.apache.graphar.core.ChunkMath;
import org.apache.graphar.core.ChunkRange;
import org.apache.graphar.core.EdgeRange;
import org.apache.graphar.core.OffsetLocation;
import org.apache.graphar.core.OrderedAdjacencyResolver;
import org.apache.graphar.info.EdgeInfo;
import org.apache.graphar.info.type.AdjListType;
import org.apache.graphar.io.BatchCursor;
import org.apache.graphar.io.ColumnRef;
import org.apache.graphar.io.PhysicalReader;
import org.apache.graphar.io.Projection;
import org.apache.graphar.io.ReadRequest;
import org.apache.graphar.io.RecordBatch;
import org.apache.graphar.io.RowRange;
import org.apache.graphar.layout.ChunkSchemas;
import org.apache.graphar.layout.ControlFiles;
import org.apache.graphar.storage.Storage;

/**
 * Reads one declared adjacency layout. Ordered layouts request just two offset values and the
 * corresponding row ranges. Unordered lookups scan the single partition containing the vertex.
 * Source-aligned lookups return outgoing edges and destination-aligned lookups return incoming
 * edges. Both preserve the original source and destination IDs.
 */
public class EdgeReader {
    private final AdjListType layout;
    private final long vertexChunkSize;
    private static final String OFFSET_COLUMN = "_graphArOffset";

    private final EdgeInfo edgeInfo;
    private final URI datasetRoot;
    private final Storage storage;
    private final PhysicalReader physicalReader;
    private final OrderedAdjacencyResolver resolver;

    EdgeReader(
            EdgeInfo edgeInfo,
            AdjListType layout,
            URI datasetRoot,
            Storage storage,
            PhysicalReader physicalReader) {
        this.edgeInfo = Objects.requireNonNull(edgeInfo, "Edge info cannot be null.");
        this.datasetRoot = DatasetUris.directory(datasetRoot);
        this.storage = Objects.requireNonNull(storage, "Storage cannot be null.");
        this.physicalReader =
                Objects.requireNonNull(physicalReader, "Physical reader cannot be null.");
        this.layout = Objects.requireNonNull(layout);
        if (!edgeInfo.hasAdjListType(layout))
            throw new IllegalArgumentException("Undeclared adjacency layout: " + layout);
        this.vertexChunkSize =
                layout.getAlignedBy().equals("src")
                        ? edgeInfo.getSrcChunkSize()
                        : edgeInfo.getDstChunkSize();
        this.resolver = layout.isOrdered() ? new OrderedAdjacencyResolver(edgeInfo, layout) : null;
    }

    /**
     * Returns the metadata that defines this edge type.
     *
     * @return the edge metadata
     */
    public EdgeInfo edgeInfo() {
        return edgeInfo;
    }

    /**
     * Returns the number of aligned vertices recorded for this adjacency list.
     *
     * @return the aligned vertex count
     * @throws IOException if the count file cannot be read
     */
    public long vertexCount() throws IOException {
        return ControlFiles.readNonNegativeLong(
                storage, DatasetUris.resolve(datasetRoot, edgeInfo.getVerticesNumFileUri(layout)));
    }

    /**
     * Divides the layout into consecutive ranges of aligned vertex partitions. Only the vertex
     * count is read during planning. A partition includes every edge chunk for its vertex chunk and
     * can be empty. Ranges balance the number of partitions so edge counts may vary.
     *
     * @param maxSplits positive upper bound on the number of ranges
     * @return disjoint partition ranges in layout order, or an empty list for zero vertices
     * @throws IllegalArgumentException if maxSplits is not positive
     * @throws IOException if the aligned vertex count cannot be read
     */
    public List<ChunkRange> splits(int maxSplits) throws IOException {
        return new ScanSplits(partitionCount(), maxSplits);
    }

    private long partitionCount() throws IOException {
        return ChunkMath.chunkCount(vertexCount(), vertexChunkSize);
    }

    /**
     * Returns the number of edges, summed over the edge count file of every partition.
     *
     * @return the edge count
     * @throws IOException if a count file cannot be read
     */
    public long edgeCount() throws IOException {
        long total = 0;
        long partitions = partitionCount();
        for (long index = 0; index < partitions; index++) {
            total = Math.addExact(total, partitionEdgeCount(index));
        }
        return total;
    }

    /**
     * Opens a cursor over the edges of one aligned vertex, in adjacency order.
     *
     * @param vertexId the aligned vertex ID
     * @return an edge cursor without edge properties
     * @throws IOException if the offset chunk cannot be read
     */
    public EdgeCursor neighbors(long vertexId) throws IOException {
        return edges(vertexId, List.of());
    }

    /**
     * Opens a cursor over the edges of one aligned vertex with the requested properties.
     *
     * @param vertexId the aligned vertex ID
     * @param properties the edge property names to read; may be empty
     * @return the edge cursor
     * @throws IOException if the offset chunk cannot be read
     */
    public EdgeCursor edges(long vertexId, Collection<String> properties) throws IOException {
        List<PropertySelection> selections =
                PropertySelection.select(edgeInfo.getPropertyGroups(), properties);
        EdgeCursor.Segments selected;
        if (layout.isOrdered()) {
            OffsetLocation location = resolver.locate(vertexId);
            selected = segments(location.vertexChunkIndex(), readOffsetPair(location));
        } else {
            long part = ChunkMath.chunkIndex(vertexId, vertexChunkSize);
            if (vertexId >= vertexCount())
                throw new IllegalArgumentException("Vertex ID out of range: " + vertexId);
            selected = segments(part, EdgeRange.fromOffsets(0, partitionEdgeCount(part)));
        }
        return new EdgeCursor(
                edgeInfo, layout, datasetRoot, physicalReader, selected, vertexId, selections);
    }

    /**
     * Opens a cursor over every edge in adjacency order, without edge properties.
     *
     * @return the edge cursor
     * @throws IOException if a count file cannot be read
     */
    public EdgeCursor scanEdges() throws IOException {
        return scanEdges(List.of());
    }

    /**
     * Opens a cursor over every edge in adjacency order with the requested properties. Chunks are
     * opened one at a time as the cursor advances.
     *
     * @param properties the edge property names to read; may be empty
     * @return the edge cursor
     * @throws IOException if a count file cannot be read
     */
    public EdgeCursor scanEdges(Collection<String> properties) throws IOException {
        return openEdges(null, properties);
    }

    /**
     * Scans the edges and selected properties of a range from {@link #splits}. Each partition is
     * identified by the chunk index of its aligned vertices. The cursor opens edge count files
     * lazily and reads no data outside the selected partitions.
     *
     * @param partitions half-open range of aligned vertex partition indexes
     * @param properties property names to read, possibly empty
     * @return an independent cursor in adjacency order
     * @throws IllegalArgumentException if the range exceeds the declared partition count
     * @throws IOException if the aligned vertex count cannot be read
     */
    public EdgeCursor scanEdges(ChunkRange partitions, Collection<String> properties)
            throws IOException {
        return openEdges(Objects.requireNonNull(partitions), properties);
    }

    private EdgeCursor openEdges(ChunkRange partitions, Collection<String> properties)
            throws IOException {
        List<PropertySelection> selections =
                PropertySelection.select(edgeInfo.getPropertyGroups(), properties);
        ChunkRange selected = ScanSplits.resolve(partitions, partitionCount());
        EdgeCursor.Segments scan =
                new EdgeCursor.Segments() {
                    private long partition = selected.begin();
                    private EdgeCursor.Segments current = () -> null;

                    @Override
                    public EdgeCursor.Segment next() throws IOException {
                        EdgeCursor.Segment next;
                        while ((next = current.next()) == null && partition < selected.end()) {
                            long count = partitionEdgeCount(partition);
                            current = segments(partition++, EdgeRange.fromOffsets(0, count));
                        }
                        return next;
                    }
                };
        return new EdgeCursor(
                edgeInfo, layout, datasetRoot, physicalReader, scan, null, selections);
    }

    private EdgeCursor.Segments segments(long partition, EdgeRange range) {
        long chunkSize = edgeInfo.getChunkSize();
        ChunkRange chunks = range.edgeChunks(chunkSize);
        return new EdgeCursor.Segments() {
            private long chunk = chunks.begin();

            @Override
            public EdgeCursor.Segment next() {
                if (chunk == chunks.end()) return null;
                long chunkStart = Math.multiplyExact(chunk, chunkSize);
                long start = Math.max(range.begin(), chunkStart) - chunkStart;
                long end = Math.min(range.end() - chunkStart, chunkSize);
                return new EdgeCursor.Segment(partition, chunk++, new RowRange(start, end));
            }
        };
    }

    private EdgeRange readOffsetPair(OffsetLocation location) throws IOException {
        URI uri = DatasetUris.resolve(datasetRoot, location.offsetChunkUri());
        ReadRequest request =
                ReadRequest.builder(uri)
                        .inputSchema(ChunkSchemas.OFFSETS)
                        .projection(Projection.of(ColumnRef.of(OFFSET_COLUMN)))
                        .rowRange(
                                new RowRange(
                                        location.offsetIndex(),
                                        Math.addExact(location.offsetIndex(), 2)))
                        .build();
        long[] pair = new long[2];
        int count = 0;
        try (BatchCursor cursor = physicalReader.read(request).cursor()) {
            while (cursor.next()) {
                RecordBatch batch = cursor.batch();
                for (int row = 0; row < batch.rowCount(); row++) {
                    Object value = batch.column(0).getObject(row);
                    if (!(value instanceof Long)) {
                        throw new IllegalArgumentException(
                                "GraphAr offset chunk " + uri + " must hold INT64 offsets.");
                    }
                    if (count == 2) {
                        throw new IllegalArgumentException(
                                "GraphAr offset chunk "
                                        + uri
                                        + " returned rows outside its range.");
                    }
                    pair[count++] = (Long) value;
                }
            }
        }
        if (count != 2) {
            throw new IllegalArgumentException(
                    "Vertex " + location.vertexId() + " has no offset pair in " + uri);
        }
        return EdgeRange.fromOffsets(pair[0], pair[1]);
    }

    private long partitionEdgeCount(long partition) throws IOException {
        return ControlFiles.readNonNegativeLong(
                storage,
                DatasetUris.resolve(datasetRoot, edgeInfo.getEdgesNumFileUri(layout, partition)));
    }
}
