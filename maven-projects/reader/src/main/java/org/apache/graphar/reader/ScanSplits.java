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

import java.util.AbstractList;
import java.util.Objects;
import java.util.RandomAccess;
import org.apache.graphar.core.ChunkRange;

/** Constant-space view of disjoint, nearly equal ranges of vertex chunks or edge partitions. */
final class ScanSplits extends AbstractList<ChunkRange> implements RandomAccess {
    private final int size;
    private final long chunks;

    ScanSplits(long chunks, int maxSplits) {
        if (maxSplits <= 0) throw new IllegalArgumentException("maxSplits must be positive");
        this.chunks = chunks;
        this.size = (int) Math.min(chunks, maxSplits);
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public ChunkRange get(int index) {
        Objects.checkIndex(index, size);
        // Distribute one extra chunk to each of the first 'remainder' splits.
        long width = chunks / size;
        long remainder = chunks % size;
        long begin = index * width + Math.min(index, remainder);
        return new ChunkRange(begin, begin + width + (index < remainder ? 1 : 0));
    }

    /** A full scan passes null internally. Public range overloads always pass a non-null range. */
    static ChunkRange resolve(ChunkRange requested, long chunks) {
        if (requested == null) return new ChunkRange(0, chunks);
        if (requested.end() > chunks)
            throw new IllegalArgumentException(requested + " exceeds chunk count " + chunks);
        return requested;
    }
}
