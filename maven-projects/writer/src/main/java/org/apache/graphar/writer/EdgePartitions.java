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
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import org.apache.graphar.core.ChunkMath;
import org.apache.graphar.info.EdgeInfo;
import org.apache.graphar.info.PropertyGroup;
import org.apache.graphar.info.type.AdjListType;
import org.apache.graphar.storage.ControlFiles;
import org.apache.graphar.storage.Storage;

/** Streams one layout in partition order with a single edge chunk and offset table in memory. */
final class EdgePartitions {
    private final EdgeInfo edge;
    private final AdjListType layout;
    private final boolean bySource;
    private final long sourceCount;
    private final long destinationCount;
    private final URI root;
    private final Storage storage;
    private final ChunkWriter chunks;

    EdgePartitions(
            EdgeInfo edge,
            AdjListType layout,
            long sourceCount,
            long destinationCount,
            URI root,
            Storage storage,
            ChunkWriter chunks) {
        this.edge = edge;
        this.layout = layout;
        this.bySource = "src".equals(layout.getAlignedBy());
        this.sourceCount = sourceCount;
        this.destinationCount = destinationCount;
        this.root = root;
        this.storage = storage;
        this.chunks = chunks;
    }

    private long aligned(EdgeRecord record) {
        return bySource ? record.source() : record.destination();
    }

    private EdgeRecord take(Iterator<EdgeRecord> records) {
        if (!records.hasNext()) return null;
        EdgeRecord record = Objects.requireNonNull(records.next(), "Null edge");
        if (record.source() >= sourceCount || record.destination() >= destinationCount) {
            throw new IllegalArgumentException(
                    "Endpoint out of range in "
                            + edge.getConcat()
                            + ": "
                            + record.source()
                            + " -> "
                            + record.destination());
        }
        for (String name : record.properties().keySet()) {
            if (!edge.hasProperty(name))
                throw new IllegalArgumentException("Undeclared edge property: " + name);
        }
        return record;
    }

    long write(Iterator<EdgeRecord> records) throws IOException {
        long vertexCount = bySource ? sourceCount : destinationCount;
        long vertexChunk = bySource ? edge.getSrcChunkSize() : edge.getDstChunkSize();
        long partitions = ChunkMath.chunkCount(vertexCount, vertexChunk);
        long total = 0;
        EdgeRecord next = take(records);
        for (long part = 0; part < partitions; part++) {
            long start = part * vertexChunk;
            int size = Math.toIntExact(Math.min(vertexCount - start, vertexChunk));
            long[] offsets = layout.isOrdered() ? new long[size + 1] : null;
            List<EdgeRecord> pending = new ArrayList<>();
            long count = 0;
            long chunk = 0;
            long minimum = start;
            while (next != null && aligned(next) < start + size) {
                long id = aligned(next);
                if (id < minimum)
                    throw new IllegalArgumentException(
                            "Edges out of order for " + layout + " at vertex " + id);
                if (offsets != null) {
                    minimum = id;
                    offsets[(int) (id - start) + 1]++;
                }
                pending.add(next);
                count = Math.incrementExact(count);
                if (pending.size() == edge.getChunkSize()) {
                    flush(part, chunk++, pending);
                    pending.clear();
                }
                next = take(records);
            }
            if (!pending.isEmpty()) flush(part, chunk, pending);
            if (offsets != null) {
                for (int i = 1; i < offsets.length; i++) offsets[i] += offsets[i - 1];
                chunks.offsets(edge.getOffsetChunkUri(layout, part), offsets);
            }
            ControlFiles.writeCount(
                    storage, root.resolve(edge.getEdgesNumFileUri(layout, part)), count);
            total = Math.addExact(total, count);
        }
        ControlFiles.writeCount(
                storage, root.resolve(edge.getVerticesNumFileUri(layout)), vertexCount);
        return total;
    }

    private void flush(long partition, long index, List<EdgeRecord> records) throws IOException {
        chunks.topology(edge.getAdjacentListChunkUri(layout, partition, index), records);
        for (PropertyGroup group : edge.getPropertyGroups()) {
            chunks.edges(
                    edge.getPropertyGroupChunkUri(group, layout, partition, index), group, records);
        }
    }
}
