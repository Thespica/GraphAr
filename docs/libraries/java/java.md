---
id: java
title: Java Library
sidebar_position: 2
---

# GraphAr Java SDK

The Java SDK reads, writes and validates GraphAr v1 datasets on Java 11.
Applications can work with local files or S3-compatible storage without building
the GraphAr C++ library, FastFFI or Spark.

## Build and run the sample

Use JDK 11 and Maven 3.9. Run these commands at the repository root.

```bash
git submodule update --init testing
mvn -f maven-projects/pom.xml -pl validator,storage-s3 -am clean install
mvn -f dev/java-sdk/pom.xml clean test
```

The first Maven command builds the SDK and its test dependencies. The second
runs an independent application against the installed artifacts. It reads the
LDBC sample, checks 53 outgoing edges for internal vertex 297, writes a small
dataset and validates it.

The examples use the development version installed above. Snapshot availability
depends on the project repository. For a released build, set `graphar.version` to
the published version of the SDK and use that version for every module.

```xml
<properties>
    <graphar.version>0.13.0-SNAPSHOT</graphar.version>
</properties>
<dependencies>
    <dependency>
        <groupId>org.apache.graphar</groupId>
        <artifactId>graphar-reader</artifactId>
        <version>${graphar.version}</version>
    </dependency>
    <dependency>
        <groupId>org.apache.graphar</groupId>
        <artifactId>graphar-storage-local</artifactId>
        <version>${graphar.version}</version>
    </dependency>
    <dependency>
        <groupId>org.apache.graphar</groupId>
        <artifactId>graphar-io-parquet</artifactId>
        <version>${graphar.version}</version>
    </dependency>
</dependencies>
```

Add `org.apache.graphar:graphar-writer` and `org.apache.graphar:graphar-validator`
for the write and validation examples. The complete consumer POM is in
`dev/java-sdk/pom.xml`.

## Read a graph

Run the following class with the repository root as the working directory.
Each cursor owns its open chunks. Use try-with-resources even when stopping early.

```java
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import org.apache.graphar.io.parquet.ParquetPhysicalReader;
import org.apache.graphar.reader.EdgeCursor;
import org.apache.graphar.reader.GraphReader;
import org.apache.graphar.reader.VertexCursor;
import org.apache.graphar.storage.local.LocalStorage;

public class ReadSample {
    public static void main(String[] args) throws Exception {
        URI input = Path.of("testing/ldbc_sample/parquet/ldbc_sample.graph.yml").toUri();
        LocalStorage storage = new LocalStorage();
        ParquetPhysicalReader parquet = new ParquetPhysicalReader(storage);
        GraphReader graph = GraphReader.open(input, storage, parquet);
        try (VertexCursor vertices = graph.scanVertices("person", List.of("id", "firstName"))) {
            if (vertices.next()) {
                System.out.println(vertices.id());
                System.out.println(vertices.properties());
            }
        }
        int count = 0;
        try (EdgeCursor edges = graph.edge("person", "knows", "person")
                .edges(297, List.of("creationDate"))) {
            while (edges.next()) {
                System.out.println(edges.edge().destination() + " " + edges.edge().properties());
                count++;
            }
        }
        System.out.println(count);
    }
}
```

Internal vertex IDs start at zero within each vertex type. The first person in
this fixture has internal ID `0` and user property `id = 933`. Edge endpoints
always use internal IDs.

- `scanVertices(type)` reads all declared properties and labels. A property
  projection skips unused groups. An empty projection visits IDs alone.
  Use `scanVertices(type, List.of(), true)` and `labels()` for labels alone.
- `edge(src, type, dst)` selects `ordered_by_source`. Pass a fourth argument
  such as `AdjListType.ordered_by_dest` for an incoming lookup. The graph must
  declare the selected layout.
- `neighbors(id)` reads topology only. `edges(id, names)` adds selected
  properties. `scanEdges()` and `scanEdges(names)` visit the entire layout.
  Source and destination retain their original direction in all four layouts.
- Ordered lookups request two offsets and the corresponding edge rows.
  Unordered lookups scan the aligned vertex partition. `EdgeCursor.reports()`
  retains the physical read reports of opened edge chunks.

When copying metadata with `GraphInfoSaver`, relative vertex and edge references
resolve from the new graph YAML. Explicit absolute child references keep their
original destinations. Use `setStoreUri` to redirect those references before
saving. Copying metadata alone leaves the payload prefix unchanged.

### Split a scan across workers

Use `graph.vertexSplits(type, maxSplits)` and `edgeReader.splits(maxSplits)`
to divide a scan into consecutive ranges. Set `maxSplits` to a positive limit
and keep the dataset unchanged until all workers finish.
Planning reads only the relevant vertex count. Each
`org.apache.graphar.core.ChunkRange` includes `begin()` and excludes `end()`.
The sample has ten person chunks, so a limit of three produces `[0, 4)`,
`[4, 7)` and `[7, 10)`. An empty vertex type produces no ranges.

The following loops use the `graph` opened above. For parallel execution,
submit each loop body to a worker. Each worker owns its cursor. Share a
reader across workers only when its storage and physical reader support
concurrent reads.

```java
for (var chunks : graph.vertexSplits("person", 3)) {
    try (VertexCursor vertices = graph.scanVertices("person", chunks, List.of("id"))) {
        while (vertices.next()) {
            System.out.println(vertices.id() + " " + vertices.properties());
        }
    }
}
var knows = graph.edge("person", "knows", "person");
for (var partitions : knows.splits(3)) {
    try (EdgeCursor edges = knows.scanEdges(partitions, List.of("creationDate"))) {
        while (edges.next()) {
            System.out.println(edges.edge().source() + " " + edges.edge().properties());
        }
    }
}
```

Vertex IDs retain their original values and `vertexCount()` reports the
total for the type. Pass `true` after the projection to include labels.
For edges, each partition corresponds to one chunk of aligned source or
destination vertices. It may contain zero or many edge chunks. The planner
balances partition counts, so the number of edges per worker can vary.
Choose one adjacency layout per edge type to avoid reading the same edges
through multiple layouts. Concatenating the results in range order reproduces
the full scan of that layout.

## Write and validate a graph

This example reuses the sample's schema, including chunk sizes, property groups
and three adjacency layouts. It creates a new directory and writes two people
and one edge. Run it from the same working directory.

```java
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.apache.graphar.io.parquet.ParquetPhysicalReader;
import org.apache.graphar.io.parquet.ParquetPhysicalWriter;
import org.apache.graphar.reader.GraphReader;
import org.apache.graphar.storage.local.LocalStorage;
import org.apache.graphar.validator.DatasetValidator;
import org.apache.graphar.validator.ValidationReport;
import org.apache.graphar.writer.EdgeRecord;
import org.apache.graphar.writer.GraphWriter;
import org.apache.graphar.writer.WriteStatistics;

public class WriteSample {
    public static void main(String[] args) throws Exception {
        LocalStorage storage = new LocalStorage();
        ParquetPhysicalReader parquet = new ParquetPhysicalReader(storage);
        URI input = Path.of("testing/ldbc_sample/parquet/ldbc_sample.graph.yml").toUri();
        GraphReader sample = GraphReader.open(input, storage, parquet);
        URI output = Files.createTempDirectory("graphar-").toUri();
        GraphWriter writer = new GraphWriter(sample.graphInfo(), output, storage,
                new ParquetPhysicalWriter(storage));
        writer.writeVertices("person", List.of(
                Map.of("id", 933L, "firstName", "Mahinda"),
                Map.of("id", 934L, "firstName", "Lin")));
        writer.writeEdges("person", "knows", "person",
                List.of(new EdgeRecord(0, 1, Map.of("creationDate", "2025-01-01"))),
                GraphWriter.EdgeOrder.SORT_IN_MEMORY);
        WriteStatistics result = writer.finish();
        ValidationReport report = new DatasetValidator(storage, parquet).validate(result.graphUri());
        if (!report.isValid()) {
            throw new IllegalStateException(report.issues().toString());
        }
        System.out.println(result.graphUri());
    }
}
```

Write each declared type once, including empty types. Write both endpoint types
before their edges. Vertex input order assigns the internal IDs. Supply labels
as a collection under `GraphWriter.LABELS` for labeled Parquet vertex types.
The writer emits each input edge once per layout. Supply reverse edges explicitly
if the dataset requires them.

The default `PRESORTED` mode streams one layout. Group records by increasing
vertex partition. Within an ordered partition, supply nondecreasing aligned IDs.
The writer buffers an edge chunk and the current partition's offsets.
`SORT_IN_MEMORY` accepts arbitrary order and multiple layouts, and holds the
edge type in memory. Choose chunk sizes that fit the available heap.

Use a fresh output prefix with a single writer. All created objects use
create-only writes. `finish()` writes the graph YAML last and returns counts and
the graph URI. Publishing several files is not atomic. After an error the writer
cannot resume, and partial files may remain. Start a retry in a fresh directory.

The validator checks declared files, count encodings, row counts, required fields,
internal indices, offsets and endpoint bounds. It also compares edge counts across
layouts and checks for a chunk immediately beyond a declared boundary. It does
not enumerate arbitrary orphan objects or check primary-key uniqueness. A report
contains located issues with codes and URIs. The default limit is 100 issues.

## Choose storage and file formats

| Module | Entry points and behavior |
| --- | --- |
| `graphar-info` | Metadata only. See [Getting started with Info](./info/getting-started.md). |
| `graphar-storage-local` | `LocalStorage` for local paths converted with `Path.toUri()`. |
| `graphar-storage-s3` | `S3Storage` takes an AWS SDK v2 `S3Client` and a local staging directory. The application owns the client. |
| `graphar-io-parquet` | `ParquetPhysicalReader` and `ParquetPhysicalWriter` support primitive and list properties. Vertex label matrices use Parquet. |
| `graphar-io-orc` | `OrcPhysicalReader` and `OrcPhysicalWriter` support primitive and list properties. |
| `graphar-io-csv` | `CsvPhysicalReader` and `CsvPhysicalWriter` use a UTF-8 header and scalar properties. Direct physical requests require `inputSchema`. |
| `graphar-core`, `graphar-layout` | Chunk arithmetic, control files, physical column schemas and storage-backed metadata loading. |
| `graphar-io-api`, `graphar-storage-api` | Format and storage extension interfaces. |

Use the same storage instance for metadata, control files and the physical backend.
The built-in writer accepts one file format per dataset. Metadata can describe
mixed formats or JSON, but the SDK has no automatic backend dispatch or JSON
payload adapter. Use `LocalDate` for dates and millisecond-precise `Instant` values
for timestamps.

The Parquet reader accepts INT64 timestamps stored in milliseconds,
microseconds or nanoseconds, including list elements. Each decoded value
must represent an exact millisecond. For example, `-1000` microseconds
becomes `Instant.ofEpochMilli(-1)`, while `-1` microsecond raises an error.
The reader treats local timestamps as UTC without applying the JVM time
zone. The writer continues to emit millisecond timestamps.

Parquet statistics filters use the unit stored in each column. When a
timestamp literal exceeds the INT64 range in that unit, the reader compares
rows directly and reports `FILTER` as declined.

For timestamps from `1969-12-31T23:59:59.001Z` through
`1969-12-31T23:59:59.999Z`, choose Parquet. The Java ORC encoder would
shift these values forward by one second. The SDK rejects them on ORC writes,
including inside lists. Both `1969-12-31T23:59:59Z` and the Unix epoch are
supported. Existing files that already contain shifted timestamps need to
be regenerated from the original data.

For direct physical reads, `ReadRequest` supports projection, a half-open row
range, typed filters and a limit. Readers apply the range before filters and the
limit afterwards. Parquet can prune row groups using statistics and reads whole
groups when a partial range lacks an offset index. The read report distinguishes
physical optimizations from fallback evaluation. Callers of `PhysicalWriter.write`
own and close the input batch cursor.

## Migrate from FastFFI

The legacy `maven-projects/java` binding is deprecated. Its build remains separate.
The new modules use Java objects and closeable cursors. Update imports and replace
native object lifetime management when porting a caller.

| Legacy use | Java SDK equivalent |
| --- | --- |
| Load graph, vertex and edge metadata | `org.apache.graphar.info.GraphInfo` and the metadata loaders, or `GraphReader.open(...).graphInfo()` |
| Vertex collection or vertex property chunk reader | `GraphReader.scanVertices` and `VertexCursor` |
| Edge collection, offset or adjacency reader | `GraphReader.edge`, `EdgeReader.edges` and `EdgeCursor` |
| Vertex and edge chunk writers | `GraphWriter.writeVertices`, `writeEdges` and `finish` |
| Direct table or chunk IO | `ReadRequest`, `WriteRequest`, `RecordBatch` and `BatchCursor` in `org.apache.graphar.io` |
