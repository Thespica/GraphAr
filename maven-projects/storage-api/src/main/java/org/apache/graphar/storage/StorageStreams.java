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

package org.apache.graphar.storage;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Objects;

/** Adapts storage objects to Java stream APIs. Closing the adapter closes its underlying handle. */
public final class StorageStreams {
    private StorageStreams() {}

    public static InputStream input(SeekableInput source) {
        Objects.requireNonNull(source);
        return new InputStream() {
            private final byte[] one = new byte[1];

            @Override
            public int read() throws IOException {
                return read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
            }

            @Override
            public int read(byte[] b, int offset, int len) throws IOException {
                Objects.checkFromIndexSize(offset, len, b.length);
                return len == 0 ? 0 : source.read(ByteBuffer.wrap(b, offset, len));
            }

            @Override
            public void close() throws IOException {
                source.close();
            }
        };
    }

    public static OutputStream output(PositionOutput target) {
        Objects.requireNonNull(target);
        return new OutputStream() {
            private final byte[] one = new byte[1];

            @Override
            public void write(int b) throws IOException {
                one[0] = (byte) b;
                target.write(one);
            }

            @Override
            public void write(byte[] b, int offset, int len) throws IOException {
                target.write(b, offset, len);
            }

            @Override
            public void flush() throws IOException {
                target.flush();
            }

            @Override
            public void close() throws IOException {
                target.close();
            }
        };
    }
}
