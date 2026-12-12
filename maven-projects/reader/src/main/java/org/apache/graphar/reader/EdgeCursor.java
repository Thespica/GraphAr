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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.graphar.info.EdgeInfo;
import org.apache.graphar.info.type.AdjListType;
import org.apache.graphar.io.PhysicalReader;
import org.apache.graphar.io.ReadReport;
import org.apache.graphar.io.ReadRequest;
import org.apache.graphar.io.RowRange;
import org.apache.graphar.layout.ChunkSchemas;

/**
 * A closeable cursor over GraphAr topology rows. Each row is joined with the same row of the
 * selected edge property chunks, which GraphAr aligns with the adjacency list.
 */
public final class EdgeCursor implements AutoCloseable {
    static final String SOURCE_COLUMN = "_graphArSrcIndex";
    static final String DESTINATION_COLUMN = "_graphArDstIndex";

    private final EdgeInfo edgeInfo;
    private final URI datasetRoot;
    private final PhysicalReader physicalReader;
    private final Segments segments;
    private final AdjListType layout;
    private final boolean bySource;
    private final Long vertexId;
    private final boolean projectedEndpoint;
    private final List<PropertySelection> selections;
    private final List<ReadReport> reports = new ArrayList<>();
    private AlignedRows rows;
    private GraphEdge current;
    private boolean closed;

    EdgeCursor(
            EdgeInfo edgeInfo,
            AdjListType layout,
            URI datasetRoot,
            PhysicalReader physicalReader,
            Segments segments,
            Long vertexId,
            List<PropertySelection> selections) {
        this.edgeInfo = edgeInfo;
        this.datasetRoot = datasetRoot;
        this.physicalReader = physicalReader;
        this.segments = segments;
        this.vertexId = vertexId;
        this.layout = layout;
        this.bySource = layout.getAlignedBy().equals("src");
        this.projectedEndpoint = vertexId != null && layout.isOrdered();
        this.selections = selections;
    }

    /**
     * Advances to the next edge.
     *
     * @return whether an edge is available
     * @throws IOException if a chunk cannot be read
     */
    public boolean next() throws IOException {
        try {
            return advance();
        } catch (IOException | RuntimeException failure) {
            try {
                close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    private boolean advance() throws IOException {
        current = null;
        while (!closed) {
            if (rows == null) {
                Segment segment = segments.next();
                if (segment == null) {
                    close();
                    return false;
                }
                rows = open(segment);
                continue;
            }
            if (!rows.next()) {
                AlignedRows finished = rows;
                rows = null;
                finished.close();
                continue;
            }
            long edgeSource =
                    projectedEndpoint && bySource ? vertexId : id(rows.value(0, 0), "source");
            long destination =
                    projectedEndpoint && !bySource
                            ? vertexId
                            : id(rows.value(0, projectedEndpoint ? 0 : 1), "destination");
            if (vertexId != null && (bySource ? edgeSource : destination) != vertexId) continue;
            Map<String, Object> properties = new LinkedHashMap<>();
            for (int index = 0; index < selections.size(); index++) {
                List<String> names = selections.get(index).names;
                for (int column = 0; column < names.size(); column++) {
                    properties.put(names.get(column), rows.value(index + 1, column));
                }
            }
            current = new GraphEdge(edgeSource, destination, properties);
            return true;
        }
        return false;
    }

    /**
     * Returns the current edge after {@link #next()} returns {@code true}.
     *
     * @return the current edge
     */
    public GraphEdge edge() {
        if (current == null) {
            throw new IllegalStateException("No current edge. Call next() first.");
        }
        return current;
    }

    /**
     * Returns the physical read reports of the chunks opened so far, in request order.
     *
     * @return the read reports
     */
    public List<ReadReport> reports() {
        return List.copyOf(reports);
    }

    @Override
    public void close() throws IOException {
        closed = true;
        current = null;
        if (rows != null) {
            AlignedRows open = rows;
            rows = null;
            open.close();
        }
    }

    private AlignedRows open(Segment segment) throws IOException {
        List<ReadRequest> requests = new ArrayList<>();
        URI adjacency =
                edgeInfo.getAdjacentListChunkUri(layout, segment.vertexChunk, segment.edgeChunk);
        List<String> endpoints =
                projectedEndpoint
                        ? List.of(bySource ? DESTINATION_COLUMN : SOURCE_COLUMN)
                        : List.of(SOURCE_COLUMN, DESTINATION_COLUMN);
        requests.add(
                AlignedRows.request(
                        datasetRoot.resolve(adjacency),
                        ChunkSchemas.TOPOLOGY,
                        endpoints,
                        segment.range));
        for (PropertySelection selection : selections) {
            URI path =
                    edgeInfo.getPropertyGroupChunkUri(
                            selection.group, layout, segment.vertexChunk, segment.edgeChunk);
            requests.add(
                    AlignedRows.request(
                            datasetRoot.resolve(path),
                            ChunkSchemas.properties(selection.group, false),
                            selection.names,
                            segment.range));
        }
        return AlignedRows.open(physicalReader, requests, reports::add);
    }

    private static long id(Object value, String kind) {
        if (!(value instanceof Long) || (Long) value < 0) {
            throw new IllegalArgumentException(
                    "GraphAr " + kind + " IDs must be non-negative INT64 values.");
        }
        return (Long) value;
    }

    interface Segments {
        Segment next() throws IOException;
    }

    static final class Segment {
        private final long vertexChunk;
        private final long edgeChunk;
        private final RowRange range;

        Segment(long vertexChunk, long edgeChunk, RowRange range) {
            this.vertexChunk = vertexChunk;
            this.edgeChunk = edgeChunk;
            this.range = range;
        }
    }
}
