# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.

"""Check GraphAr metadata and Java CSV, ORC and Parquet output against the C++ bindings."""

from collections import Counter
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory

from graphar import EdgesCollection, GraphInfo, VerticesCollection
from graphar.types import AdjListType


ROOT = Path(__file__).resolve().parents[2]
GRAPH = "ldbc_sample.graph.yml"
TRIPLET = ("person", "knows", "person")


def dump_metadata(graph, directory):
    """Keep the original payload prefix and regenerate all metadata with C++."""
    directory.mkdir()
    (directory / GRAPH).write_text(graph.dump(), encoding="utf-8")
    (directory / "person.vertex.yaml").write_text(
        graph.get_vertex_info("person").dump(), encoding="utf-8"
    )
    (directory / "person_knows_person.edge.yaml").write_text(
        graph.get_edge_info(*TRIPLET).dump(), encoding="utf-8"
    )
    return directory / GRAPH


def vertices(graph):
    columns = ("id", "firstName", "lastName", "gender")
    return [
        (v.id(), *(v.property(name) for name in columns))
        for v in VerticesCollection.Make(graph, "person")
    ]


def edges(graph, layout):
    return Counter(
        (e.source(), e.destination(), e.property("creationDate"))
        for e in EdgesCollection.Make(graph, *TRIPLET, layout)
    )


def maven(pom, *args):
    subprocess.run(
        ["mvn", "-B", "-ntp", "-f", str(ROOT / pom), *args, "test"], check=True
    )


def check_metadata(graph):
    assert graph.is_validated()
    assert graph.get_name() == "metadata"
    assert graph.get_labels() == ["customer", "supplier"]
    assert graph.get_extra_info() == {"source": "fixture"}
    vertex = graph.get_vertex_info("person")
    assert vertex.get_labels() == graph.get_labels()
    assert vertex.get_chunk_size() == 100
    assert vertex.is_primary_key("id") and not vertex.is_nullable_key("id")
    assert not vertex.is_nullable_key("score")
    assert vertex.is_nullable_key("tags")
    assert vertex.get_property_type("tags").to_type_name() == "list<string>"
    assert [g.get_file_type().name for g in vertex.get_property_groups()] == [
        "CSV", "PARQUET", "ORC"
    ]


def verify_metadata(work):
    fixture = ROOT / "maven-projects/info/src/test/resources/compatibility/metadata.graph.yml"
    first = GraphInfo.load(str(fixture))
    check_metadata(first)
    for index in range(2):
        native = work / f"native-metadata-{index}"
        native.mkdir()
        source = native / "metadata.graph.yml"
        source.write_text(first.dump(), encoding="utf-8")
        (native / "person.vertex.yaml").write_text(
            first.get_vertex_info("person").dump(), encoding="utf-8"
        )
        output = work / f"java-metadata-{index}" / source.name
        maven(
            "maven-projects/pom.xml",
            "-pl", "info",
            "-Dtest=MetadataCompatibilityTest",
            f"-Dgraphar.metadata.input={source}",
            f"-Dgraphar.metadata.output={output}",
        )
        first = GraphInfo.load(str(output))
        check_metadata(first)


def verify_other_formats(work):
    maven(
        "maven-projects/pom.xml",
        "-pl", "validator", "-am",
        "-Dtest=FormatCompatibilityTest",
        "-Dsurefire.failIfNoSpecifiedTests=false",
        f"-Dgraphar.interop.csv={work / 'csv'}",
        f"-Dgraphar.interop.orc={work / 'orc'}",
    )
    for fmt in ("csv", "orc"):
        original = GraphInfo.load(str(ROOT / "testing/ldbc_sample" / fmt / GRAPH))
        written = GraphInfo.load(str(work / fmt / GRAPH))
        assert written.is_validated()
        assert vertices(written) == vertices(original)
        expected = edges(original, AdjListType.ordered_by_source)
        assert sum(expected.values()) == 6626
        for layout in (AdjListType.ordered_by_source, AdjListType.ordered_by_dest):
            assert edges(written, layout) == expected, (fmt, layout)


def verify(work):
    original = GraphInfo.load(str(ROOT / "testing/ldbc_sample/parquet" / GRAPH))
    source = dump_metadata(original, work / "native")
    java = work / "java"
    maven(
        "maven-projects/pom.xml",
        "-pl", "writer", "-am",
        "-Dtest=LdbcRoundTripTest",
        "-Dsurefire.failIfNoSpecifiedTests=false",
        f"-Dgraphar.interop.input={source}",
        f"-Dgraphar.interop.output={java}",
    )
    written = GraphInfo.load(str(java / GRAPH))
    assert written.is_validated()
    assert vertices(written) == vertices(original)
    expected = edges(original, AdjListType.ordered_by_source)
    assert sum(expected.values()) == 6626
    for layout in (
        AdjListType.ordered_by_source,
        AdjListType.ordered_by_dest,
        AdjListType.unordered_by_source,
    ):
        assert edges(written, layout) == expected, layout
    returned = dump_metadata(written, work / "returned")
    maven("dev/java-sdk/pom.xml", f"-Dgraphar.interop.input={returned}")


if __name__ == "__main__":
    with TemporaryDirectory() as tmp:
        verify_metadata(Path(tmp))
        verify(Path(tmp))
        verify_other_formats(Path(tmp))
