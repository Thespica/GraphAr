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

package org.apache.graphar.layout;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.apache.graphar.info.loader.StringGraphInfoLoader;
import org.apache.graphar.storage.InputFile;
import org.apache.graphar.storage.SeekableInput;
import org.apache.graphar.storage.Storage;

/** Loads YAML through the same storage adapter used for the graph's payloads. */
public final class StorageGraphInfoLoader extends StringGraphInfoLoader {
    private final Storage storage;

    public StorageGraphInfoLoader(Storage storage) {
        this.storage = Objects.requireNonNull(storage);
    }

    @Override
    public String readYaml(URI uri) throws IOException {
        InputFile file = storage.inputFile(uri);
        long size = file.size();
        // SnakeYAML defaults to three million code points. UTF-8 uses at most four bytes per point.
        if (size < 0 || size > 12L * 1024 * 1024)
            throw new IOException("Invalid YAML file size at " + uri);
        ByteBuffer bytes = ByteBuffer.allocate((int) size);
        try (SeekableInput in = file.open()) {
            in.readFully(bytes);
        }
        return StandardCharsets.UTF_8.newDecoder().decode(bytes.flip()).toString();
    }
}
