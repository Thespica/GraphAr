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
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.apache.graphar.info.AdjacentList;
import org.apache.graphar.info.EdgeInfo;
import org.apache.graphar.info.GraphInfo;
import org.apache.graphar.info.Property;
import org.apache.graphar.info.PropertyGroup;
import org.apache.graphar.info.VertexInfo;
import org.apache.graphar.info.type.Cardinality;
import org.apache.graphar.info.type.FileType;
import org.apache.graphar.util.GeneralParams;

/** Checks a schema before opening any output and makes all generated YAML references portable. */
final class OutputLayout {
    private OutputLayout() {}

    static URI directory(URI directory) {
        if (!directory.isAbsolute()
                || directory.isOpaque()
                || directory.getQuery() != null
                || directory.getFragment() != null)
            throw new IllegalArgumentException("Invalid output directory: " + directory);
        URI normalized = directory.normalize();
        return normalized.getPath().endsWith("/") ? normalized : URI.create(normalized + "/");
    }

    static GraphInfo prepare(GraphInfo schema, FileType format) {
        Objects.requireNonNull(format);
        if (!schema.isValidated()) throw new IllegalArgumentException("Invalid GraphAr schema");
        if (schema.getVersion() != null && schema.getVersion().getVersion() != 1)
            throw new IllegalArgumentException("Only GraphAr v1 is supported");
        name(schema.getName());
        Set<String> directories = new HashSet<>();
        for (VertexInfo vertex : schema.getVertexInfos()) {
            name(vertex.getType());
            prefix(vertex.getBaseUri(), directories);
            chunkSize(vertex.getChunkSize());
            if (!vertex.getLabels().isEmpty()) {
                requireFormat(FileType.PARQUET, format);
                if (vertex.hasProperty(GraphWriter.LABELS)
                        || vertex.getLabels().stream().anyMatch(String::isBlank)
                        || new HashSet<>(vertex.getLabels()).size() != vertex.getLabels().size())
                    throw new IllegalArgumentException(
                            "Invalid label declaration for " + vertex.getType());
            }
            groups(vertex.getPropertyGroups(), format, true, !vertex.getLabels().isEmpty());
        }
        for (EdgeInfo edge : schema.getEdgeInfos()) {
            name(edge.getEdgeType());
            prefix(edge.getBaseUri(), directories);
            chunkSize(edge.getChunkSize());
            if (schema.getVertexInfo(edge.getSrcType()).getChunkSize() != edge.getSrcChunkSize()
                    || schema.getVertexInfo(edge.getDstType()).getChunkSize()
                            != edge.getDstChunkSize())
                throw new IllegalArgumentException(
                        "Endpoint chunk sizes disagree for " + edge.getConcat());
            Set<String> layouts = new HashSet<>();
            for (AdjacentList list : edge.getAdjacentLists().values()) {
                prefix(list.getBaseUri(), layouts);
                requireFormat(list.getFileType(), format);
            }
            groups(edge.getPropertyGroups(), format, false, false);
        }
        // Omit the graph prefix so both the C++ and Java loaders resolve it from the graph file.
        return new GraphInfo(
                schema.getName(),
                schema.getVertexInfos(),
                schema.getEdgeInfos(),
                "",
                schema.getVersion() == null ? "gar/v1" : schema.getVersion().toString(),
                schema.getLabels(),
                schema.getExtraInfo());
    }

    private static void chunkSize(long size) {
        if (size <= 0 || size >= Integer.MAX_VALUE)
            throw new IllegalArgumentException("Chunk size cannot be buffered: " + size);
    }

    private static void groups(
            List<PropertyGroup> groups, FileType format, boolean vertex, boolean labels) {
        Set<String> paths = new HashSet<>();
        if (labels) paths.add("labels");
        if (!vertex) {
            paths.add("adj_list");
            paths.add("offset");
        }
        for (PropertyGroup group : groups) {
            requireFormat(group.getFileType(), format);
            prefix(group.getBaseUri(), paths);
            for (Property p : group) {
                if (p.getName().isBlank() || p.getName().equals(GeneralParams.vertexIndexCol))
                    throw new IllegalArgumentException("Invalid property name: " + p.getName());
                if (format == FileType.CSV
                        && (p.getDataType().isList() || p.getCardinality() != Cardinality.SINGLE))
                    throw new IllegalArgumentException(
                            "CSV requires scalar properties: " + p.getName());
                if (p.getCardinality() != Cardinality.SINGLE
                        && (!vertex || p.getDataType().isList()))
                    throw new IllegalArgumentException("Invalid cardinality for " + p.getName());
            }
        }
    }

    private static void requireFormat(FileType actual, FileType format) {
        if (actual != format)
            throw new IllegalArgumentException(
                    "Expected " + format + " but schema declares " + actual);
    }

    private static void name(String value) {
        if (value.isBlank()
                || !value.matches("[\\p{L}\\p{N}_.-]+")
                || value.equals(".")
                || value.equals(".."))
            throw new IllegalArgumentException("Invalid metadata file name: " + value);
    }

    private static void prefix(URI path, Set<String> seen) {
        if (path.isAbsolute()
                || path.getRawAuthority() != null
                || path.getFragment() != null
                || path.getQuery() != null
                || path.getRawPath().matches("(?i).*%2f.*")
                || path.getPath().startsWith("/")
                || path.getPath().contains("\\")
                || path.getPath().isBlank())
            throw new IllegalArgumentException("Expected a relative output prefix: " + path);
        String prefix = path.getPath();
        for (String part : prefix.split("/")) {
            if (part.equals("..") || part.equals(".") || part.isEmpty())
                throw new IllegalArgumentException("Unsafe output prefix: " + path);
        }
        if (!seen.add(prefix.replaceFirst("/$", "")))
            throw new IllegalArgumentException("Duplicate output prefix: " + path);
    }
}
