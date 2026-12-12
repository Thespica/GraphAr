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

package org.apache.graphar.io.orc;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import org.apache.graphar.storage.OutputFile;
import org.apache.graphar.storage.SeekableInput;
import org.apache.graphar.storage.Storage;
import org.apache.graphar.storage.StorageStreams;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FSDataInputStream;
import org.apache.hadoop.fs.FSDataOutputStream;
import org.apache.hadoop.fs.FSInputStream;
import org.apache.hadoop.fs.FileStatus;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.fs.permission.FsPermission;
import org.apache.hadoop.util.Progressable;

/** Single-object adapter. ORC receives no filesystem access outside the supplied storage object. */
final class OrcStorage extends FileSystem {
    static final Path CHUNK = new Path("graphar:///chunk");
    private final URI object;
    private final Storage storage;

    OrcStorage(Storage storage, URI object) {
        this.storage = storage;
        this.object = object;
        setConf(new Configuration(false));
    }

    @Override
    public URI getUri() {
        return URI.create("graphar:///");
    }

    private void check(Path path) throws IOException {
        if (!CHUNK.equals(path)) throw new IOException("Unexpected ORC path " + path);
    }

    @Override
    public FileStatus getFileStatus(Path path) throws IOException {
        check(path);
        return new FileStatus(
                storage.inputFile(object).size(), false, 1, 64L * 1024 * 1024, 0, path);
    }

    @Override
    public FSDataInputStream open(Path path, int bufferSize) throws IOException {
        check(path);
        SeekableInput input = storage.inputFile(object).open();
        return new FSDataInputStream(
                new FSInputStream() {
                    private final InputStream stream = StorageStreams.input(input);

                    @Override
                    public void seek(long offset) throws IOException {
                        input.seek(offset);
                    }

                    @Override
                    public long getPos() throws IOException {
                        return input.position();
                    }

                    @Override
                    public boolean seekToNewSource(long offset) {
                        return false;
                    }

                    @Override
                    public int read() throws IOException {
                        return stream.read();
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        return stream.read(b, off, len);
                    }

                    @Override
                    public void close() throws IOException {
                        stream.close();
                    }
                });
    }

    @Override
    public FSDataOutputStream create(
            Path path,
            FsPermission permission,
            boolean overwrite,
            int bufferSize,
            short replication,
            long blockSize,
            Progressable progress)
            throws IOException {
        check(path);
        OutputFile file = storage.outputFile(object);
        return new FSDataOutputStream(
                StorageStreams.output(overwrite ? file.createOrOverwrite() : file.create()), null);
    }

    @Override
    public Path getWorkingDirectory() {
        return CHUNK.getParent();
    }

    @Override
    public void setWorkingDirectory(Path path) {
        throw new UnsupportedOperationException();
    }

    @Override
    public FSDataOutputStream append(Path path, int size, Progressable progress) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean rename(Path from, Path to) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean delete(Path path, boolean recursive) {
        throw new UnsupportedOperationException();
    }

    @Override
    public FileStatus[] listStatus(Path path) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean mkdirs(Path path, FsPermission permissions) {
        throw new UnsupportedOperationException();
    }
}
