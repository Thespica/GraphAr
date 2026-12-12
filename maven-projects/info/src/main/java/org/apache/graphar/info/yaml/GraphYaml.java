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

package org.apache.graphar.info.yaml;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import org.apache.graphar.info.GraphInfo;
import org.apache.graphar.info.VersionInfo;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.introspector.Property;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.representer.Representer;

public class GraphYaml {
    private String name;
    private String prefix;
    private List<String> vertices;
    private List<String> edges;
    private List<String> labels;
    private List<ExtraInfoYaml> extra_info;
    private String version;

    public static DumperOptions getDumperOptions() {
        DumperOptions dumperOption = new DumperOptions();
        dumperOption.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        dumperOption.setIndent(4);
        dumperOption.setIndicatorIndent(2);
        dumperOption.setPrettyFlow(true);
        return dumperOption;
    }

    /**
     * SnakeYAML retains object identity and traversal state while representing each document.
     *
     * @return an independent representer for one YAML document
     */
    public static Representer getRepresenter() {
        Representer representer =
                new Representer(getDumperOptions()) {
                    @Override
                    protected NodeTuple representJavaBeanProperty(
                            Object javaBean,
                            Property property,
                            Object propertyValue,
                            Tag customTag) {
                        // if value of property is null, ignore it.
                        if (propertyValue == null) {
                            return null;
                        } else {
                            return super.representJavaBeanProperty(
                                    javaBean, property, propertyValue, customTag);
                        }
                    }
                };
        representer.addClassTag(GraphYaml.class, Tag.MAP);
        representer.addClassTag(ExtraInfoYaml.class, Tag.MAP);
        representer.addClassTag(VertexYaml.class, Tag.MAP);
        representer.addClassTag(EdgeYaml.class, Tag.MAP);
        return representer;
    }

    public GraphYaml() {
        this.name = "";
        this.prefix = "";
        this.vertices = new ArrayList<>();
        this.edges = new ArrayList<>();
        this.labels = null;
        this.extra_info = null;
        this.version = "";
    }

    public GraphYaml(GraphInfo graphInfo) {
        this(null, graphInfo);
    }

    public GraphYaml(URI graphInfoStoreUri, GraphInfo graphInfo) {
        this.name = graphInfo.getName();
        this.prefix = "".equals(graphInfo.getPrefix()) ? null : graphInfo.getPrefix();
        this.version =
                Optional.of(graphInfo)
                        .map(GraphInfo::getVersion)
                        .map(VersionInfo::toString)
                        .orElse(null);
        this.vertices =
                graphInfo.getVertexInfos().stream()
                        .map(
                                vertexInfo -> {
                                    URI storeUri = graphInfo.getStoreUri(vertexInfo);
                                    if (graphInfoStoreUri != null) {
                                        storeUri =
                                                graphInfoStoreUri.resolve(".").relativize(storeUri);
                                    }
                                    return storeUri.toString();
                                })
                        .collect(Collectors.toList());
        this.edges =
                graphInfo.getEdgeInfos().stream()
                        .map(
                                edgeInfo -> {
                                    URI storeUri = graphInfo.getStoreUri(edgeInfo);
                                    if (graphInfoStoreUri != null) {
                                        storeUri =
                                                graphInfoStoreUri.resolve(".").relativize(storeUri);
                                    }
                                    return storeUri.toString();
                                })
                        .collect(Collectors.toList());
        this.labels =
                graphInfo.getLabels().isEmpty() ? null : new ArrayList<>(graphInfo.getLabels());
        this.extra_info =
                graphInfo.getExtraInfo().isEmpty()
                        ? null
                        : graphInfo.getExtraInfo().entrySet().stream()
                                .map(entry -> new ExtraInfoYaml(entry.getKey(), entry.getValue()))
                                .collect(Collectors.toList());
        this.version =
                Optional.of(graphInfo)
                        .map(GraphInfo::getVersion)
                        .map(VersionInfo::toString)
                        .orElse(null);
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getPrefix() {
        return prefix;
    }

    public void setPrefix(String prefix) {
        this.prefix = prefix;
    }

    public List<String> getVertices() {
        return vertices;
    }

    public void setVertices(List<String> vertices) {
        this.vertices = vertices;
    }

    public List<String> getEdges() {
        return edges;
    }

    public void setEdges(List<String> edges) {
        this.edges = edges;
    }

    public List<String> getLabels() {
        return labels;
    }

    public void setLabels(List<String> labels) {
        this.labels = labels;
    }

    public List<ExtraInfoYaml> getExtra_info() {
        return extra_info;
    }

    public void setExtra_info(List<ExtraInfoYaml> extra_info) {
        this.extra_info = extra_info;
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }
}
