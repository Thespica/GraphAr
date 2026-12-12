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
import java.util.Objects;
import java.util.Optional;
import org.apache.graphar.io.BatchCursor;
import org.apache.graphar.io.PhysicalWriter;
import org.apache.graphar.io.RecordBatch;
import org.apache.graphar.io.WriteMode;
import org.apache.graphar.io.WriteRequest;
import org.apache.graphar.storage.Storage;
import org.apache.hadoop.hive.ql.exec.vector.VectorizedRowBatch;
import org.apache.orc.OrcFile;
import org.apache.orc.TypeDescription;
import org.apache.orc.Writer;

/**
 * Writes vector batches to a single ORC object through the configured storage adapter.
 *
 * <p>The writer rejects timestamps from -999 through -1 epoch milliseconds, including list
 * elements. The ORC Java encoder would store these instants one second late.
 */
public final class OrcPhysicalWriter implements PhysicalWriter {
    private final Storage storage;

    public OrcPhysicalWriter(Storage storage) {
        this.storage = Objects.requireNonNull(storage);
    }

    @Override
    public Optional<String> formatName() {
        return Optional.of("orc");
    }

    @Override
    public void write(WriteRequest request, BatchCursor batches) throws IOException {
        if (request.mode() == WriteMode.APPEND)
            throw new UnsupportedOperationException("ORC append is unsupported");
        OrcStorage fs = new OrcStorage(storage, request.uri());
        TypeDescription schema = OrcColumns.schema(request.schema());
        OrcFile.WriterOptions options =
                OrcFile.writerOptions(fs.getConf())
                        .fileSystem(fs)
                        .useUTCTimestamp(true)
                        .overwrite(request.mode() == WriteMode.OVERWRITE)
                        .setSchema(schema);
        try (Writer writer = OrcFile.createWriter(OrcStorage.CHUNK, options)) {
            VectorizedRowBatch rows = schema.createRowBatch();
            while (batches.next()) {
                RecordBatch batch = batches.batch();
                if (!request.schema().equals(batch.schema()))
                    throw new IllegalArgumentException("ORC batch schema mismatch");
                for (int i = 0; i < batch.rowCount(); i++) {
                    for (int j = 0; j < batch.columnCount(); j++) {
                        OrcColumns.put(
                                request.schema().fields().get(j),
                                rows.cols[j],
                                rows.size,
                                batch.column(j).getObject(i));
                    }
                    if (++rows.size == rows.getMaxSize()) {
                        writer.addRowBatch(rows);
                        rows.reset();
                    }
                }
            }
            if (rows.size > 0) writer.addRowBatch(rows);
        }
    }
}
