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

import java.net.URI;
import java.util.Map;

/** Counts of logical records, independent of how many physical layouts were emitted. */
public final class WriteStatistics {
    private final URI graphUri;
    private final Map<String, Long> vertices;
    private final Map<String, Long> edges;
    private final long chunks;

    WriteStatistics(URI uri, Map<String, Long> vertices, Map<String, Long> edges, long chunks) {
        graphUri = uri;
        this.vertices = Map.copyOf(vertices);
        this.edges = Map.copyOf(edges);
        this.chunks = chunks;
    }

    /** @return the published graph YAML URI */
    public URI graphUri() {
        return graphUri;
    }

    /** @return logical vertex counts by type */
    public Map<String, Long> vertexCounts() {
        return vertices;
    }

    /** @return logical edge counts by concatenated triplet */
    public Map<String, Long> edgeCounts() {
        return edges;
    }

    /** @return number of physical payload files, including offsets and properties */
    public long chunkCount() {
        return chunks;
    }
}
