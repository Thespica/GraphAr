# Java SDK defects reproduced on the base revision

The base revision was `66d644764cd315ca81d80e3a2680340b2b2c59d9`.
The comparison ran five test classes from this branch against an exported copy of that revision on JDK 11 and Maven 3.9.9.
Of 27 tests, 11 failed assertions and 2 raised errors. All 27 pass on this branch.
The failing cases were added during this work. The failures describe behavior already present at the base revision.

## Reproduced defects

Each row is one failing case on the base revision. All are fixed on this branch.

| Area | Reproduction and observed impact | Regression test |
| --- | --- | --- |
| Vertex paths | A vertex prefix of `vertex/person` and group prefix of `name` resolved to `vertex/chunk1`. The last segments of both directories were lost. | `MetadataRegressionTest.treatsPrefixesAsDirectories` |
| Property groups | Starting with one group and appending two dropped the first addition. Reusing the builder could also change the result. | `MetadataRegressionTest.builderKeepsEachAddedGroup` |
| Column order | Appending a property rebuilt prior columns from an unordered lookup map. Starting with both possible orders of two fields demonstrated a reordering that could break CSV header matching. | `MetadataRegressionTest.appendingPropertyPreservesDeclaredColumnOrder` |
| Empty types | Building a vertex with no property groups left a null group container. Accessing the groups threw a null pointer exception. | `MetadataRegressionTest.builderAllowsTypesWithoutProperties` |
| Vertex labels | Adding a label to a builder changed the labels on a previously built vertex. | `MetadataRegressionTest.builtLabelsAreIndependentOfLaterAdditions` |
| Saving a copy | A loader expanded relative metadata references into absolute source paths. Saving into another directory rewrote the original child instead of copying it. The reproduction uses disposable input files and compares the original bytes. The loader now retains the references as declared. | `MetadataRegressionTest.savingLoadedGraphKeepsRelativeChildrenAndLeavesSourceUntouched` |
| Metadata location | Saving to a local `file:` URI treated the full URI as a filesystem path. Reloading the intended file failed. The test includes a space and non-ASCII characters. | `MetadataCompatibilityTest.portableMetadataSurvivesLoadAndSave` |
| Stream loader | A successful YAML load left its input stream open. | `MetadataRegressionTest.streamLoaderClosesInput` |
| Reader loader | Malformed YAML left the supplied reader open. | `MetadataRegressionTest.readerLoaderClosesMalformedInput` |
| Metadata saver | A dump that failed validation left its output writer open. | `MetadataRegressionTest.saverClosesFailedOutput` |
| YAML serialization | Independent dumps reused one mutable SnakeYAML representer. The test detects the shared instance deterministically and exercises parallel dumps after the fix. Data corruption was not observed. | `GraphInfoMetadataTest.concurrentDumpsKeepIndependentState` |
| Timestamp precision | A nanosecond value was accepted into a millisecond batch, allowing Parquet conversion to discard sub-millisecond precision. Such values are now rejected. | `RecordBatchesTest.rejectsSubMillisecondTimestampsRatherThanTruncating` |
| Cursor ownership | The Parquet writer closed the input cursor before the caller did. This conflicted with `PhysicalWriterContractTest.leavesTheSuppliedCursorForItsOwnerToClose`. Callers should use try-with-resources. | `ParquetPhysicalWriterModeTest.cursorIsClosedOnlyByTheCaller` |

## Additional findings from artifact and code inspection

- **Parquet POM, fixed.** The installed base `graphar-io-parquet` POM retained `${graphar.version}` in both the parent and project versions. The module now runs the same flattening step as the other SDK modules. The independent consumer verifies resolution outside the reactor.
- **Local YAML reads, fixed.** The string loader relied on `available()`, one unchecked read and the default charset. It now reads the entire file as UTF-8. The potential short read was identified in review without a reproducible truncation on the local filesystem.

## Reproducing the comparison

Run the following from this branch's repository root using Bash. Only test files are copied into the temporary export. Maven runs all three affected modules even when a test fails. Check the individual Surefire reports because the final exit status of the baseline command ignores test failures.

```bash
set -eu
original=$(mktemp -d)
git archive 66d6447 maven-projects | tar -x -C "$original"
for name in MetadataRegressionTest GraphInfoMetadataTest MetadataCompatibilityTest RecordBatchesTest ParquetPhysicalWriterModeTest
do
    file=$(find maven-projects/{info,io-api,io-parquet}/src/test -name "$name.java")
    cp "$file" "$original/$file"
done
cp -R maven-projects/info/src/test/resources "$original/maven-projects/info/src/test/"
tests=MetadataRegressionTest,GraphInfoMetadataTest,MetadataCompatibilityTest,RecordBatchesTest,ParquetPhysicalWriterModeTest
mvn -f "$original/maven-projects/pom.xml" -pl info,io-parquet -am test \
    -Dtest="$tests" -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=true
mvn -f maven-projects/pom.xml -pl info,io-parquet -am test \
    -Dtest="$tests" -Dsurefire.failIfNoSpecifiedTests=false
```

## Separate observations during development

- The C++ Python binding used for the compatibility run (`graphar 0.13.0.dev1`) returned empty labels for the YAML flow sequence `[customer, supplier]`. It preserved both labels with block sequences. The shared fixture and Java dumper use block sequences. No C++ code was changed. This observation applies to the tested binary.
- The new graph writer now checks that a built-in backend agrees with the requested file type before opening output. The new validator checks required fields, projected names and column types. These checks concern code introduced on this branch.

## Findings before adding split scans

The split scan work started at `d844028d5274268a28bd99b75b0395d84d8207a4`.
These observations are separate from the earlier regression test comparison.

- **Reader test license header, fixed.** Lines 5 and 8 of
  `OrderedSourceNeighborsTest.java` contained `FIXTUREright ownership` and
  `obtain a FIXTURE`. Revision `20abf4c` introduced both substitutions.
  The standard ASF wording has been restored.
- **Javadoc warnings, open.** A fresh export built successfully with JDK 11
  and Maven 3.9.9. Javadoc reported 164 missing `@param`, `@return` or
  `@throws` tags across `info` (5), `storage-api` (36), `io-api` (100),
  `storage-s3` (3) and `core` (20). These counts reflect the warnings printed
  by the build. Javadoc limits the number it displays for each module.

Run from the repository root to reproduce both observations.

```bash
git grep -n -e 'FIXTUREright' -e 'obtain a FIXTURE' d844028 -- maven-projects/reader
base=$(mktemp -d)
git archive d844028 maven-projects | tar -x -C "$base"
mvn -B -ntp -f "$base/maven-projects/pom.xml" -pl validator,storage-s3 -am package \
    -DskipTests > "$base/build.log" 2>&1
grep -E 'warning: no @(param|return|throws)' "$base/build.log" | wc -l
```

## Edge metadata builder regressions

On the same `d844028` export, the six new `EdgeInfoTest` cases produced four
assertion failures and two exceptions. All six pass after the fix. Each call
to `EdgeInfoBuilder.build()` now constructs an independent snapshot from the
builder's inputs.

| Regression test | Behavior on `d844028` |
| --- | --- |
| `builderRetainsAddedPropertyGroupsOnReuse` | Calling `build()` twice changed the group list from `[id]` to `[]`. |
| `builderAppendsEveryGroupToTheInitialGroupsInOrder` | Appending two groups to `[id]` kept only the last addition, losing `firstName_lastName_gender`. |
| `builderKeepsPreviousLayoutsIndependent` | Adding a destination layout also changed the edge metadata returned by an earlier build. |
| `builderAcceptsImmutableLayoutMaps` | Adding a layout to an initial `Map.of(...)` threw `UnsupportedOperationException` because the builder mutated the supplied map. |
| `builderDerivesTheTripletFromCurrentTypes` | Changing the destination type to `city` still produced a triplet ending in `person`. |
| `builderDerivesTheBaseUriFromTheCurrentPrefix` | Changing the prefix to `second/` raised a conflict with the previously derived URI `first/`. |

To reproduce the comparison, copy only the updated test into a fresh export.
The first Maven command is expected to fail.

```bash
base=$(mktemp -d)
git archive d844028 maven-projects | tar -x -C "$base"
test_file=maven-projects/info/src/test/java/org/apache/graphar/info/EdgeInfoTest.java
cp "$test_file" "$base/$test_file"
mvn -B -ntp -f "$base/maven-projects/pom.xml" -pl info -Dtest='EdgeInfoTest#builder*' test
mvn -B -ntp -f maven-projects/pom.xml -pl info -Dtest='EdgeInfoTest#builder*' test
```

## ORC timestamps around the Unix epoch

The ORC module at `dfcb99f` was unchanged from `d844028`. A physical ORC
write of each millisecond from -5000 through 5000 produced 999 differences
on read with both the Java SDK and PyArrow 26.0.1. Every input from -999
through -1 came back exactly one second late. For example, -1 became 999.
The boundary values -1000 and 0 round-tripped correctly.

ORC Java 1.9.8 truncates milliseconds toward zero in
`TimestampTreeWriter.writeBatch`. In this interval, the whole seconds and
the non-negative fraction therefore match a legitimate post-epoch value.
Structural validation of the resulting file cannot recover the original
instant. The SDK now rejects those values on write, including list elements.
The [ORC v1 timestamp encoding](https://orc.apache.org/specification/ORCv1/#timestamp-columns)
uses an unsigned secondary stream for nanoseconds.

In the other direction, a PyArrow writer can produce a negative nanosecond
remainder for pre-epoch values. The previous SDK failed when Hive passed
that remainder to `java.sql.Timestamp`. The reader now checks the fraction
against the vector's epoch milliseconds and accepts both representations.
For both UTC and timezone-free Arrow timestamps in millisecond and nanosecond
columns, all 10,001 millisecond-aligned values per file matched on read.

To reproduce the original two assertion failures and one exception, run the
five ORC timestamp tests against an export of the previous revision. All five
pass with the updated module.

```bash
base=$(mktemp -d)
git archive dfcb99f maven-projects | tar -x -C "$base"
test_file=maven-projects/io-orc/src/test/java/org/apache/graphar/io/orc/OrcTimestampTest.java
mkdir -p "$base/$(dirname "$test_file")"
cp "$test_file" "$base/$test_file"
mvn -B -ntp -f "$base/maven-projects/pom.xml" -pl io-orc -am test \
    -Dtest=OrcTimestampTest -Dsurefire.failIfNoSpecifiedTests=false
mvn -B -ntp -f maven-projects/pom.xml -pl io-orc -am test \
    -Dtest=OrcTimestampTest -Dsurefire.failIfNoSpecifiedTests=false
```

## Parquet timestamp units

At `c53ccd1`, the Parquet reader rejected any timestamp annotation other
than `MILLIS` when opening a file. Reading
`testing/ldbc_sample/parquet/ldbc_sample_timestamp.graph.yml` failed with
`Unsupported Parquet column creationDate-timestamp: only millisecond timestamps are supported`.
The sample stores microseconds. All 6,626 values in the ordered source
layout are multiples of 1,000 and match the UTC strings in the companion
graph. The first timestamp is `2010-07-30T15:19:53.298Z`.

The reader now converts exact milliseconds from `MICROS` and `NANOS`
columns and list elements. It rejects finer precision during decoding.
Statistics comparisons use the physical unit and fall back to row-level
filtering on overflow. The writer still produces `MILLIS`.

To compare the previous and updated readers, run the following commands
from the repository root with the testing submodule initialized. On the
previous revision, four generated cases and the graph fixture raised the
unit error. The writer check passed on both revisions.

```bash
base=$(mktemp -d)
git archive c53ccd1 maven-projects | tar -x -C "$base"
ln -s "$PWD/testing" "$base/testing"
for file in maven-projects/io-parquet/src/test/java/org/apache/graphar/io/parquet/{ParquetTimestampTest,ParquetSpecConformanceTest}.java \
    maven-projects/reader/src/test/java/org/apache/graphar/reader/GraphReaderFixtureTest.java
do
    cp "$file" "$base/$file"
done
tests='ParquetTimestampTest,ParquetSpecConformanceTest#writesMillisecondTimestamps,GraphReaderFixtureTest#readsEveryMicrosecondTimestampInTheCanonicalGraph'
mvn -B -ntp -f "$base/maven-projects/pom.xml" -pl reader -am test \
    -Dtest="$tests" -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=true
mvn -B -ntp -f maven-projects/pom.xml -pl reader -am test \
    -Dtest="$tests" -Dsurefire.failIfNoSpecifiedTests=false
```
