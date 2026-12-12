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

"""Use the GraphAr C++ bindings as an independent check of Java Parquet output."""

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
        verify(Path(tmp))
