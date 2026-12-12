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

"""Inspect the SDK artifacts in a local Maven repository without deploying them."""

import argparse
from pathlib import Path
import xml.etree.ElementTree as ET
from zipfile import ZipFile

GROUP = "org.apache.graphar"
NS = "{http://maven.apache.org/POM/4.0.0}"
ROOT = Path(__file__).resolve().parents[2] / "maven-projects" / "pom.xml"
PROJECT = ET.parse(ROOT).getroot()
VERSION = PROJECT.findtext(f"{NS}properties/{NS}graphar.version")
MODULES = [
    "graphar-" + m.text
    for m in PROJECT.findall(f"{NS}modules/{NS}module")
    if m.text not in {"java", "spark"}
]


def check_jar(path, suffix):
    with ZipFile(path) as jar:
        contents = set(jar.namelist())
        if suffix == "-javadoc":
            expected = {"index.html"}
        elif suffix == "-sources":
            if not any(name.endswith(".java") for name in contents):
                raise ValueError(f"No Java sources in {path}")
            return
        else:
            expected = {"META-INF/" + name for name in ("LICENSE", "NOTICE", "DISCLAIMER")}
            if not any(name.endswith(".class") for name in contents):
                raise ValueError(f"No classes in {path}")
        if not expected <= contents:
            raise ValueError(f"{path} missing {expected - contents}")


def verify(root, version, sources):
    for module in MODULES:
        directory = root / "org/apache/graphar" / module / version
        base = f"{module}-{version}"
        file = directory / f"{base}.pom"
        pom = ET.parse(file).getroot()
        if pom.find(f"{NS}parent") is not None:
            raise ValueError(f"Unflattened parent in {file}")
        required = {"groupId": GROUP, "artifactId": module, "version": version}
        for key, value in required.items():
            if pom.findtext(NS + key) != value:
                raise ValueError(f"Expected {key} {value} in {file}")
        for tag in ["name", "description", "url", "developers", "licenses", "scm"]:
            if pom.find(NS + tag) is None:
                raise ValueError(f"Missing {tag} in {file}")
        for dep in pom.findall(f"{NS}dependencies/{NS}dependency"):
            group = dep.findtext(NS + "groupId")
            target = dep.findtext(NS + "artifactId")
            dep_version = dep.findtext(NS + "version")
            if not dep_version or "${" in dep_version:
                raise ValueError(f"Unresolved version for {target} in {file}")
            if group == GROUP and (target not in MODULES or dep_version != version):
                raise ValueError(f"Unexpected GraphAr dependency {target} in {file}")
            if group in {"org.apache.spark", "com.alibaba.fastffi"}:
                raise ValueError(f"Unexpected dependency {group} in {file}")
        for suffix in ["", "-javadoc"] + (["-sources"] if sources else []):
            check_jar(directory / f"{base}{suffix}.jar", suffix)
        print(f"Verified {GROUP}:{module}:{version}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", type=Path, default=Path.home() / ".m2/repository")
    parser.add_argument("--version", default=VERSION)
    parser.add_argument("--sources", action="store_true", help="Also require source jars")
    args = parser.parse_args()
    verify(args.repository, args.version, args.sources)
