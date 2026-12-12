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

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.graphar.core.ChunkMath;
import org.apache.graphar.core.ChunkRange;
import org.apache.graphar.info.VertexInfo;
import org.apache.graphar.io.PhysicalReader;
import org.apache.graphar.io.ReadRequest;
import org.apache.graphar.io.RowRange;
import org.apache.graphar.layout.ChunkSchemas;

/**
 * Streams one vertex type in internal ID order. Only the projected groups of the current chunk are
 * open. Close the cursor when leaving a scan early.
 */
public final class VertexCursor implements Closeable {
    private final VertexInfo info;
    private final URI root;
    private final PhysicalReader reader;
    private final List<PropertySelection> selections;
    private final long count;
    private final long endId;
    private final List<String> labelNames;
    private Set<String> labels = Set.of();
    private long nextId;
    private AlignedRows rows;
    private Map<String, Object> current;
    private boolean closed;

    VertexCursor(
            VertexInfo info,
            List<PropertySelection> selections,
            boolean includeLabels,
            URI root,
            PhysicalReader reader,
            long count,
            ChunkRange chunks) {
        this.info = info;
        this.root = root;
        this.labelNames = includeLabels ? info.getLabels() : List.of();
        this.reader = reader;
        this.selections = selections;
        this.count = count;
        long size = info.getChunkSize();
        long total = ChunkMath.chunkCount(count, size);
        ChunkRange selected = ScanSplits.resolve(chunks, total);
        // The exclusive boundary of a partial last chunk can overflow a long if multiplied.
        this.nextId = selected.begin() == total ? count : selected.begin() * size;
        this.endId = selected.end() == total ? count : selected.end() * size;
    }

    /** @return the declared vertex count for the entire type, even on a partial scan */
    public long vertexCount() {
        return count;
    }

    /**
     * Advances to the next vertex, closing exhausted property groups on chunk boundaries.
     *
     * @return whether a vertex is available
     * @throws IOException if a selected chunk cannot be read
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
        if (closed) return false;
        if (nextId == endId || nextId % info.getChunkSize() == 0) {
            if (rows != null) {
                // One more advance checks for excess rows returned by a backend.
                try (AlignedRows previous = rows) {
                    rows = null;
                    previous.next();
                }
            }
            if (nextId == endId) {
                close();
                return false;
            }
            if (!selections.isEmpty() || !labelNames.isEmpty()) rows = openChunk();
        }
        if (rows != null && !rows.next()) throw new IOException("Missing vertex " + nextId);
        Map<String, Object> values = new LinkedHashMap<>();
        for (int group = 0; group < selections.size(); group++) {
            List<String> names = selections.get(group).names;
            for (int column = 0; column < names.size(); column++) {
                values.put(names.get(column), rows.value(group, column));
            }
        }
        if (!labelNames.isEmpty()) {
            Set<String> present = new LinkedHashSet<>();
            for (int column = 0; column < labelNames.size(); column++) {
                Object flag = rows.value(selections.size(), column);
                if (!(flag instanceof Boolean))
                    throw new IOException("Invalid label for vertex " + nextId);
                if ((Boolean) flag) present.add(labelNames.get(column));
            }
            labels = Collections.unmodifiableSet(present);
        }
        current = Collections.unmodifiableMap(values);
        nextId++;
        return true;
    }

    /** @return the current internal ID, independent of any user-defined primary key */
    public long id() {
        requireCurrent();
        return nextId - 1;
    }

    /** @return the selected values of this vertex, including nulls */
    public Map<String, Object> properties() {
        requireCurrent();
        return current;
    }

    /** @return labels for this vertex, or an empty set if labels were omitted */
    public Set<String> labels() {
        requireCurrent();
        return labels;
    }

    private void requireCurrent() {
        if (current == null)
            throw new IllegalStateException("No current vertex. Call next() first.");
    }

    private AlignedRows openChunk() throws IOException {
        long chunk = nextId / info.getChunkSize();
        List<ReadRequest> requests = new ArrayList<>();
        RowRange range = new RowRange(0, Math.min(endId - nextId, info.getChunkSize()));
        for (PropertySelection selection : selections) {
            URI path = info.getPropertyGroupChunkUri(selection.group, chunk);
            requests.add(
                    AlignedRows.request(
                            root.resolve(path),
                            ChunkSchemas.properties(selection.group, true),
                            selection.names,
                            range));
        }
        if (!labelNames.isEmpty()) {
            requests.add(
                    AlignedRows.request(
                            root.resolve(info.getLabelChunkUri(chunk)),
                            ChunkSchemas.labels(info),
                            labelNames,
                            range));
        }
        return AlignedRows.open(reader, requests, report -> {});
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
}
