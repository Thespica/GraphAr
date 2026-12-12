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

import java.util.ArrayList;
import java.util.List;
import org.apache.graphar.info.Property;
import org.apache.graphar.info.PropertyGroup;
import org.apache.graphar.info.VertexInfo;
import org.apache.graphar.info.type.Cardinality;
import org.apache.graphar.info.type.DataType;
import org.apache.graphar.io.ColumnType;
import org.apache.graphar.io.Field;
import org.apache.graphar.io.Schema;
import org.apache.graphar.util.GeneralParams;

/** Maps GraphAr logical metadata to physical columns without a dependency on a file format. */
public final class ChunkSchemas {
    private ChunkSchemas() {}

    public static final Schema TOPOLOGY =
            new Schema(List.of(id(GeneralParams.srcIndexCol), id(GeneralParams.dstIndexCol)));
    public static final Schema OFFSETS = new Schema(List.of(id(GeneralParams.offsetCol)));

    private static Field id(String name) {
        return new Field(name, ColumnType.of(ColumnType.Kind.INT64), false);
    }

    /**
     * One boolean column per label, aligned by vertex position without an index column.
     *
     * @param vertex vertex type declaring the labels
     * @return fields in declaration order
     */
    public static Schema labels(VertexInfo vertex) {
        List<Field> fields = new ArrayList<>();
        for (String label : vertex.getLabels()) {
            fields.add(new Field(label, ColumnType.of(ColumnType.Kind.BOOLEAN), false));
        }
        return new Schema(fields);
    }

    /**
     * Full physical schema of a group, including the internal vertex index for vertex chunks.
     *
     * @param group property group to encode
     * @param vertex whether to prepend the internal vertex index
     * @return physical fields in file order
     */
    public static Schema properties(PropertyGroup group, boolean vertex) {
        List<Field> fields = new ArrayList<>();
        if (vertex) fields.add(id(GeneralParams.vertexIndexCol));
        for (Property p : group) {
            ColumnType type = type(p.getDataType());
            if (p.getCardinality() != Cardinality.SINGLE) type = ColumnType.listOf(type);
            fields.add(new Field(p.getName(), type, p.isNullable()));
        }
        return new Schema(fields);
    }

    private static ColumnType type(DataType type) {
        if (type.isList()) return ColumnType.listOf(type(type.getValueType()));
        if (type == DataType.BOOL) return ColumnType.of(ColumnType.Kind.BOOLEAN);
        if (type == DataType.INT32) return ColumnType.of(ColumnType.Kind.INT32);
        if (type == DataType.INT64) return ColumnType.of(ColumnType.Kind.INT64);
        if (type == DataType.FLOAT) return ColumnType.of(ColumnType.Kind.FLOAT32);
        if (type == DataType.DOUBLE) return ColumnType.of(ColumnType.Kind.FLOAT64);
        if (type == DataType.STRING) return ColumnType.of(ColumnType.Kind.STRING);
        if (type == DataType.DATE) return ColumnType.of(ColumnType.Kind.DATE);
        if (type == DataType.TIMESTAMP) return ColumnType.of(ColumnType.Kind.TIMESTAMP_MILLIS);
        throw new IllegalArgumentException("Unknown GraphAr type " + type);
    }
}
