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

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.apache.graphar.io.ColumnType;
import org.apache.graphar.io.Field;
import org.apache.graphar.io.Schema;
import org.apache.hadoop.hive.ql.exec.vector.BytesColumnVector;
import org.apache.hadoop.hive.ql.exec.vector.ColumnVector;
import org.apache.hadoop.hive.ql.exec.vector.DoubleColumnVector;
import org.apache.hadoop.hive.ql.exec.vector.ListColumnVector;
import org.apache.hadoop.hive.ql.exec.vector.LongColumnVector;
import org.apache.hadoop.hive.ql.exec.vector.TimestampColumnVector;
import org.apache.orc.TypeDescription;

/** Conversion between GraphAr primitive/list columns and ORC's vector representation. */
final class OrcColumns {
    private OrcColumns() {}

    static Schema schema(TypeDescription root) {
        if (root.getCategory() != TypeDescription.Category.STRUCT)
            throw new IllegalArgumentException("Expected ORC struct");
        List<Field> fields = new ArrayList<>();
        for (int i = 0; i < root.getChildren().size(); i++) {
            fields.add(
                    new Field(root.getFieldNames().get(i), type(root.getChildren().get(i)), true));
        }
        return new Schema(fields);
    }

    private static ColumnType type(TypeDescription orc) {
        switch (orc.getCategory()) {
            case BOOLEAN:
                return ColumnType.of(ColumnType.Kind.BOOLEAN);
            case BYTE:
                return ColumnType.of(ColumnType.Kind.INT8);
            case SHORT:
                return ColumnType.of(ColumnType.Kind.INT16);
            case INT:
                return ColumnType.of(ColumnType.Kind.INT32);
            case LONG:
                return ColumnType.of(ColumnType.Kind.INT64);
            case FLOAT:
                return ColumnType.of(ColumnType.Kind.FLOAT32);
            case DOUBLE:
                return ColumnType.of(ColumnType.Kind.FLOAT64);
            case STRING:
                return ColumnType.of(ColumnType.Kind.STRING);
            case DATE:
                return ColumnType.of(ColumnType.Kind.DATE);
            case TIMESTAMP:
            case TIMESTAMP_INSTANT:
                return ColumnType.of(ColumnType.Kind.TIMESTAMP_MILLIS);
            case LIST:
                return ColumnType.listOf(type(orc.getChildren().get(0)));
            default:
                throw new IllegalArgumentException("Unsupported ORC type " + orc);
        }
    }

    static TypeDescription schema(Schema schema) {
        TypeDescription root = TypeDescription.createStruct();
        for (Field field : schema.fields()) root.addField(field.name(), type(field.type()));
        return root;
    }

    private static TypeDescription type(ColumnType type) {
        switch (type.kind()) {
            case BOOLEAN:
                return TypeDescription.createBoolean();
            case INT8:
                return TypeDescription.createByte();
            case INT16:
                return TypeDescription.createShort();
            case INT32:
                return TypeDescription.createInt();
            case INT64:
                return TypeDescription.createLong();
            case FLOAT32:
                return TypeDescription.createFloat();
            case FLOAT64:
                return TypeDescription.createDouble();
            case STRING:
                return TypeDescription.createString();
            case DATE:
                return TypeDescription.createDate();
            case TIMESTAMP_MILLIS:
                return TypeDescription.createTimestampInstant();
            case LIST:
                return TypeDescription.createList(type(type.elementType().orElseThrow()));
            default:
                throw new IllegalArgumentException("Unsupported ORC type " + type.kind());
        }
    }

    static Object get(ColumnType type, ColumnVector vector, int row) {
        if (vector.isRepeating) row = 0;
        if (!vector.noNulls && vector.isNull[row]) return null;
        switch (type.kind()) {
            case BOOLEAN:
                return ((LongColumnVector) vector).vector[row] != 0;
            case INT8:
                return (byte) ((LongColumnVector) vector).vector[row];
            case INT16:
                return (short) ((LongColumnVector) vector).vector[row];
            case INT32:
                return Math.toIntExact(((LongColumnVector) vector).vector[row]);
            case INT64:
                return ((LongColumnVector) vector).vector[row];
            case FLOAT32:
                return (float) ((DoubleColumnVector) vector).vector[row];
            case FLOAT64:
                return ((DoubleColumnVector) vector).vector[row];
            case STRING:
                BytesColumnVector bytes = (BytesColumnVector) vector;
                return new String(
                        bytes.vector[row],
                        bytes.start[row],
                        bytes.length[row],
                        StandardCharsets.UTF_8);
            case DATE:
                return LocalDate.ofEpochDay(((LongColumnVector) vector).vector[row]);
            case TIMESTAMP_MILLIS:
                TimestampColumnVector timestamps = (TimestampColumnVector) vector;
                long millis = timestamps.time[row];
                int nanos = timestamps.nanos[row];
                if (nanos % 1_000_000 != 0)
                    throw new IllegalArgumentException("Expected millisecond ORC timestamp");
                // Java ORC supplies a non-negative fraction. Arrow can supply a signed
                // remainder for pre-epoch values, which java.sql.Timestamp rejects.
                int fraction = nanos / 1_000_000;
                if (fraction != Math.floorMod(millis, 1000) && fraction != millis % 1000)
                    throw new IllegalArgumentException("Inconsistent ORC timestamp fraction");
                return Instant.ofEpochMilli(millis);
            case LIST:
                ListColumnVector list = (ListColumnVector) vector;
                int start = Math.toIntExact(list.offsets[row]);
                int length = Math.toIntExact(list.lengths[row]);
                List<Object> values = new ArrayList<>(length);
                ColumnType element = type.elementType().orElseThrow();
                for (int i = 0; i < length; i++) values.add(get(element, list.child, start + i));
                return values;
            default:
                throw new IllegalArgumentException("Unsupported ORC type " + type.kind());
        }
    }

    static void put(Field field, ColumnVector vector, int row, Object value) {
        if (value == null) {
            if (!field.nullable())
                throw new IllegalArgumentException("Missing required field " + field.name());
            vector.noNulls = false;
            vector.isNull[row] = true;
            return;
        }
        vector.isNull[row] = false;
        switch (field.type().kind()) {
            case BOOLEAN:
                ((LongColumnVector) vector).vector[row] = (Boolean) value ? 1 : 0;
                break;
            case INT8:
            case INT16:
            case INT32:
            case INT64:
                ((LongColumnVector) vector).vector[row] = ((Number) value).longValue();
                break;
            case FLOAT32:
            case FLOAT64:
                ((DoubleColumnVector) vector).vector[row] = ((Number) value).doubleValue();
                break;
            case STRING:
                byte[] bytes = ((String) value).getBytes(StandardCharsets.UTF_8);
                ((BytesColumnVector) vector).setRef(row, bytes, 0, bytes.length);
                break;
            case DATE:
                ((LongColumnVector) vector).vector[row] = ((LocalDate) value).toEpochDay();
                break;
            case TIMESTAMP_MILLIS:
                Instant timestamp = (Instant) value;
                if (timestamp.getNano() % 1_000_000 != 0)
                    throw new IllegalArgumentException(
                            "Expected millisecond precision for " + field.name());
                // ORC Java truncates milliseconds toward zero when writing whole seconds.
                // In (-1000, 0) ms that loses the sign and collides with a post-epoch value.
                if (timestamp.getEpochSecond() == -1 && timestamp.getNano() != 0)
                    throw new IllegalArgumentException(
                            "ORC cannot encode timestamp "
                                    + timestamp
                                    + " without shifting it by one second. Use Parquet for epoch milliseconds -999 through -1.");
                ((TimestampColumnVector) vector).set(row, Timestamp.from(timestamp));
                break;
            case LIST:
                ListColumnVector list = (ListColumnVector) vector;
                List<?> items = (List<?>) value;
                list.offsets[row] = list.childCount;
                list.lengths[row] = items.size();
                list.child.ensureSize(Math.addExact(list.childCount, items.size()), true);
                Field child = field.type().children().get(0);
                for (Object item : items) put(child, list.child, list.childCount++, item);
                break;
            default:
                throw new IllegalArgumentException("Unsupported ORC type " + field.type().kind());
        }
    }
}
