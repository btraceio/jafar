# Shapes that lie

The bugs collected here share one shape: code reads a structure by *assuming* what is inside it,
the assumption is wrong, and nothing complains. No exception, no log line — just an empty list, a
null, or a plausible wrong answer that survives review and testing.

They are collected here because the next one is coming, and it will look exactly like these. When
you read a `Map`, a wrapped value, or a metadata list in this codebase, assume it is not the shape
you expect and check. Add what you find to this list.

---

## The pattern

```java
Object raw = clazz.get("fields");          // exists
if (raw instanceof List<?> list) {          // true
  for (Object entry : list) {
    if (entry instanceof Map<?, ?> field) { // false, for every element
      ...
    }
  }
}
return fields;                              // empty, silently
```

Every step succeeds. The key is right, the type check is right, and the result is empty because the
list holds rendered strings rather than maps. A `getOrDefault`, an `instanceof` that fails, or a
`catch` around the wrong scope all produce the same non-event.

**What catches it:** looking at the value, not the control flow. Print it, assert on it, or drive
the code and read what came out the far end — see
[R9 in Verification.md](Verification.md#r9-inspect-the-payload-not-the-exit-status).

---

## The cases

### A string constant is not a string

The untyped parser delivers a string constant as a single-entry map, `{string=[B}`, not as `[B`.

- **`AllocationAggregator` read `objectClass.name` as a plain `String`.** It was a wrapped constant,
  so every real recording aggregated to nothing. The existing tests all fed a flattened shape the
  parser never emits, so they passed.
- **Egress redaction replaced every wrapped constant.** `string` is in the default redact list —
  meaning *a field named string* — but the wrapper's inner key is literally `string`, so class
  names, symbols and group-by keys reaching the model became `{string=<redacted>}`. The redaction
  looked like it was working. Fixed by unwrapping before the decision, so the decision is taken on
  the outer field's real name.
- **A column name chosen for display was redacted too.** `jafar-shell` remembered the values of a
  projected path (`show events/jdk.GarbageCollection/cause`) for `explain` under the table's
  `value` header — and `value` is in the same default list, so the model received `<redacted>`
  for every value, and a fluent answer anyway. They are now remembered under the projected path
  (`cause`, `stackTrace/frames/0/lineNumber`), so the decision is again taken on the field's real
  name; `ShellArtifactTest.projectedValuesReachExplainUnredacted` passes what the shell remembers
  through the real `Redactor`.

- **The unified shell printed the wrapper.** `jafar-shell`'s `printResult` handed JFR rows
  straight to `TableFormatter` and its CSV/JSON writers, so `gc-analysis.jfrs` grouped by
  `{name=G1New}` and `thread-profiling.jfrs` by `{string=java/lang/Object}`. jfr-shell never showed
  it because its `TableRenderer.toCell` collapses a single-entry map — a rule that lived in a
  renderer, so a second shell with its own renderer did not inherit it — and nor did jfr-shell's
  own CSV and JSON writers, which printed `{name=G1New}` and `"name": {"name": "G1New"}`. The rule
  now lives in `ConstantValues` (jfr-shell), used by jfr-shell's CSV/JSON output and by every
  format of `jafar-shell` (`Shell.forDisplay`).

### A single-entry map is not always a wrapper

The converse of the above, and the first version of that fix got it wrong. The wrapper is a plain
`java.util.HashMap`, so nothing about the value says "constant": `metadata/jdk.types.Symbol` has
one field, its `fieldsByName` is `{string={name=string, type=java.lang.String, ...}}`, and
collapsing every single-entry cell of a JFR result printed it as the inner map — the field's name
gone, in `--format json` where a script would read it. `ConstantValues.holdsRecordingValues`
decides by where the rows came from instead: `events/` and `constants/` hold recording values and
are unwrapped; `metadata/` and `chunks/` are structure and are not. jfr-shell's table still
collapses every single-entry cell, whatever the root; a table is for reading, not for parsing.

`JfrAnalyses.unwrapValue` handles the `ArrayType`/`ComplexType` case; `Redactor` handles the
single-entry-map case; `TuiTableRenderer.unwrap` handles both for display, and `ConstantValues`
decides when display may use it. If you are reading event values anywhere else, one of those
applies.

### A display list is not a data list

`MetadataSource.loadClass` returns both:

| Key | Contents |
|---|---|
| `fields` | `List<String>` — rendered for display, e.g. `sampledThread:java.lang.Thread @Label(Thread)` |
| `fieldsByName` | `Map<String, Map<String, Object>>` — the structured `name`/`type`/`dimension` |

Reading `fields` and testing each element for a `Map` yields an empty list and no error. The first
run of the field-metadata feature produced labels and descriptions for every type with every field
list silently empty.

### A declared type is not a present type

`JFRSession.scanMetadata` reads every chunk's metadata and skips its events, so `getAvailableTypes()`
returns every type the JVM *registered* — including those that emitted nothing. A recording made
with an agent that ships its own sampler lists an empty `jdk.ExecutionSample` beside a vendor type
holding thousands of events.

This is not a bug in the session; it is what metadata means. It becomes a bug when something
downstream treats the list as "what is in this recording" — which is how `as-query` came to offer a model
an empty `jdk.ExecutionSample` and watch it query that instead of `datadog.ExecutionSample`. The
model chose correctly from a list that was wrong.

### A count field is not a count

`JFRSession.eventTypeCounts` is seeded to `0L` from metadata and incremented only while a query's
handlers run. Before any query, every value is zero — and zero is indistinguishable from "no events"
unless you know that. `getEventTypeCounts()` is truthful only after a scan; for real counts use
`JfrPathEvaluator.countAllEventTypes`, which is one header pass, or none when the recording has a
valid index (`io.jafar.shell.index`; the pass builds one).

Related: the numbers shown by `metadata --events-only` are **class IDs**, not counts.
`jdk.ActiveRecording` displays as `1830` and has one event.

### A checkpoint's pool is not that checkpoint's entries

`CheckpointEvent.readConstantPools` adds every checkpoint's entries to **one pool per type per
chunk** (`addOrGetConstantPool`). The pool a `ChunkParserListener` sees in `onCheckpoint` therefore
holds everything read so far in the chunk, and it grows with each checkpoint. `JafarSources` drained
and counted the whole pool at every checkpoint. Chunk 1 of `tck-test.jfr` has 152 checkpoints, so
its 875 distinct `jdk.types.Symbol` ids came back as 28882 rows: `cp/jdk.types.Symbol` answered
31390 instead of 3383, and `loadSummary` and `crossref`'s `cpTotal` summed the same growing sizes.
The answer hid behind a concurrency bug that made it vary (see `ChunkParserListener` in
[Architecture.md](Architecture.md#key-classes-to-understand)). Once the race was fixed, the count was
stable but still wrong. Counting distinct ids per chunk is what showed the error.

The opposite shortcut fails too: `getAvailableTypes` stopped at the first checkpoint it saw, which
in chunk 1 holds 1 of the chunk's 29 types, so it reported 13 of the recording's 32 types.

Read a chunk's pools once, when they are complete. `StreamingChunkParser` reads the whole checkpoint
chain before the first event, so that is at the first event or at chunk end; the checkpoint whose
`nextOffsetDelta` is 0 is also the last one read. `ConstantPoolChunkLocalityTest` and the TCK's
constant pool checks pin the counts.

### A missing column is not an error

`Values.get(row, path)` returns `null` when the path names nothing, and `compareValues(null, null)`
is `0`. A sort whose key resolves to nothing therefore succeeds, orders nothing, and returns the
input order — which for `top(n, ...)` means the first n rows presented as the top n.

`groupBy` names its output `key` and the aggregate after the function (`sum`, `count`, …), so

```
events/jdk.JavaMonitorEnter | groupBy(monitorClass, agg=sum, value=duration) | top(10, by=value)
```

had no `value` column to read and returned ten arbitrary monitors. That query is an example in
`LanguageReference`, so it is a line every model was shown. `sortBy` caught the same mistake —
it checks the first row and throws `field 'value' not found. Available: [sum, key]` — which is why
this surfaced there first and stayed invisible in `top`.

Both now read `value` as the aggregate column (`resolveAggregateAlias`), and `groupBy` rejects a key
that matched no event rather than returning nothing. The general point stands for any new operator:
**a path that resolves to null must be distinguishable from a value that is null.** Validate against
the first row, as `applySortBy` does, or count what you consumed, as `aggregateGroupBy` does.

### An event's thread is not always `eventThread`

`jdk.ExecutionSample` and `jdk.NativeMethodSample` carry the sampled thread in `sampledThread` and
have no `eventThread`; `jdk.JavaMonitorEnter` and `datadog.ExecutionSample` carry `eventThread`.
`JfrAnalyses.extractThreadId` read only `eventThread`, got `null` for every sample and returned
`"unknown"`, so `jfr_tsa` counted one thread for any recording of JDK samples and called it healthy
(#222). The test recording it ran on was a Datadog one, whose samples do have `eventThread`, so it
passed. The thread now comes from `sampledThread` when present, else `eventThread`.

The same assumption sat in two more places. `decorateByTime` defaulted to `eventThread/javaThreadId`
on both sides, so the documented "samples during monitor waits" query decorated nothing - and its
test built `jdk.ExecutionSample` maps with an `eventThread`, a shape the real event never has.
Stack profiles read `eventThread` first, so the same sample got another thread's name there than in
`jfr_tsa`. All three now ask `EventThreads` (`shell-core`, `io.jafar.shell.jfrpath`); attribute an
event to a thread through it, not by naming a field.

The default made it silent: a literal `"unknown"` is a valid thread name to everything downstream.
When code reads a field of more than one event type, check each type's metadata
(`jfr metadata --events <type>`), build synthetic events in the real shape, and test on a recording
of the type users have, not the one at hand. `JfrAnalysesThreadAttributionTest` records its own
`jdk.ExecutionSample` for this reason.

### A type id is not a type

A metadata class id names a type **within one chunk**. Chunks written by different producers — a
JVM's own chunk and an agent's, concatenated — assign ids independently. `tck-test.jfr` has two
chunks and 50 of its 290 ids name different types in each: id 125 is `jdk.CompilerConfiguration` in
chunk 1 and `datadog.ProfilerCounter` in chunk 2; even `long` is `#11` in one and `#219` in the
other.

`UntypedDeserializerCache` is shared by every chunk of a parse and was keyed by that id. Whichever
chunk generated a deserializer for id 125 first owned it, and the other chunk's events were decoded
with the wrong layout — `IOException: Unexpected string constant id: 85` when the misread landed on
a string, a plausible wrong map when it did not. Chunks parse on parallel threads, so *which* type
won varied between runs: `Code generation failed for datadog.ProfilerCounter` appeared in two runs
and in none of the next five. It looked flaky and was deterministic per ordering.

The cache is now keyed by `UntypedCodeGenerator.cacheKey` — name, id and full reachable layout —
and each chunk keeps its own id → deserializer map. Since then the cache has outgrown the parse: a
`ParsingContext` hands one cache to every untyped parse made from it, so the same key now has to
hold between *recordings*. It does, for the reason it holds between chunks — a chunk is
self-contained, so two chunks of one file are no more related than two files — and
`SharedUntypedDeserializerCacheTest` pins it with recordings that reuse an id, rename a field, or
differ only in a `@Timestamp` annotation. The typed path was already safe: it chooses its
cache by `MetadataFingerprint`. Anything else that outlives a chunk must not be keyed by a class id
either.

Nor by `MetadataClass.equals`: it compares id, name, supertype and fields, and `MetadataField.equals`
compares only type id, constant-pool flag, dimension and declaring type — **not field names, not
annotations**. `TemporalNormalizer` cached each class's tick-normalization table in a static map
under that equality, so two chunks declaring the same `test.T {a: long}`, one with
`@Timestamp("TICKS")` on `a` and one without, shared one table: whichever chunk was decoded first
decided for both, and the other got raw ticks as epoch nanos or the reverse, on the generic path and
the generated one (`TemporalAnnotationPerChunkTest`). The table now lives on the `MetadataClass`
instance, which is per chunk. The generated path's structural key spells names out, length-prefixed,
so a field name cannot pass for key syntax.

The same equality made `CodeGenerator`'s set of the fields an interface reads count
`jdk.ExecutionSample.eventThread` as read when the interface declared only `sampledThread` (both
pooled `java.lang.Thread` references): the constructor stored it into an `eventThread_ref` no
accessor had declared, and an interface reading only raw pool indices failed with
`NoSuchFieldError` (`TypedRawAccessorOnlyTest`). A set meaning "these fields of this class" is an
identity set.

### A build-time handler is not a runtime handler

`jafar-processor` generates handlers without the recording's metadata, and its output was wrong on
real recordings in several ways while every test passed - the existing tests only checked the
generated source text. They were found by compiling, loading and running that output: the skip by
the first such test, the other two by comparing build-time against runtime handlers event by event
on a JVM recording with the same interfaces; the byte by reading the generator against the JDK's
reader.

- **A skip that consumed nothing.** Undeclared fields were skipped with
  `TypeSkipper.skip(MetadataField, ...)`, which called `fieldType.skipDirect(stream)`. A primitive
  class has no fields, so its skipper has no instructions: an undeclared `long startTime` consumed
  nothing, and `seq` came back as `-665084514` (the low bits of `startTime`). It now uses the same
  per-field instructions as skipping the owning type. Those instructions had a gap of their own:
  inside array elements an array instruction was run as a no-op and its element count as an
  instruction, so an array of an inline type with an array field was misskipped - and constant pool
  entries after such an entry were indexed at the wrong offset, resolving to `null`
  (`NestedArraySkipTest`). A pooled field is one varint, the entry's index, whatever the entry's
  type, and the skipper now decides on the pool flag first, as go-parser's `skipFieldValue` does.
  It used to skip a pooled field of a primitive type as that primitive (4 bytes for a `float`)
  where the value reader reads the varint, misframing every entry after it
  (`PooledSimpleTypeSkipTest`). Unwrapping simple types before that check would have done the same
  to a pooled simple type wrapping a `byte`; it never happened only because `unwrappable` compared
  a scalar's dimension with `0` (it is `-1`) and never unwrapped.
- **A storage guessed from the Java type.** A complex accessor was read as a pool reference and a
  `String` accessor as an inline value, but in JVM recordings `StackTrace.frames` is inline and
  `ExecutionSample.state` is a pooled `ThreadState`. Both were misread silently. The read is now
  chosen from the metadata once per metadata class (`Plan` in `HandlerTemplate.java`): an inline
  complex value is read in place by a new instance of the nested type's generated handler, and a
  pooled simple type behind a `String` accessor is resolved through the field type's pool and
  unwrapped. Two things to know when touching it: `MetadataField.getDimension()` is `-1`, not `0`,
  for a non-array field (a `== 0` check rejected every `ThreadState`), and the pool entry of a
  simple type comes back as a `String` when `parser-codegen` is on the classpath but as a
  one-entry `Map` without it (`MutableConstantPool.get` falls back to `MapValueBuilder`) -
  `jafar-processor`'s own tests run without it, the comparison below with it, so both are
  covered. Shapes no read handles (a `float` accessor for an `int`, an inline value whose type has
  no generated handler) still fail naming the field.
- **One instance for every pooled entry.** A factory's `get` returns one reused handler per thread,
  and the constant pool cached that instance for every entry: 935 of 1,261 samples named the wrong
  thread, while every name was a real one. Pooled entries now come from `HandlerFactory.create`.
- **A byte read as a varint.** A JFR `byte` is one raw byte (the JDK's `ParserFactory.ByteParser`
  reads it with `readByte()`), but generated handlers used `readVarint()`, so any negative byte
  also swallowed the next byte and shifted every field after it.

Watch the comparison, not the values: each value looked right. The comparison that settles it:
record with `java -XX:StartFlightRecording=filename=rec.jfr,settings=profile` running a small
workload, read every `jdk.ExecutionSample`'s thread, state and frames (method and class names,
line numbers) through the same interfaces with build-time and with runtime handlers, and diff the
output. Call `ignoreDiscoveredFactories()` on the parser of the runtime run, or it uses the
factories it discovers and both runs are build-time; print the class of one event to be sure which
ran.

### Two interfaces for one JFR type in one parser

The typed parser decodes each JFR type into one interface: `MetadataClass` holds one deserializer
and one factory, and a constant pool caches each entry decoded once for every field that refers to
it. `TypedJafarParserImpl` kept the first interface it saw for a type in `globalHandlerMap` and
ignored later ones, and a registered factory put its own interface there when the parser was
created. A handler for a second interface was registered under a class no event is dispatched to:
on `parser-codegen`'s JMH classpath, where `jafar-processor` builds factories for
`io.jafar.parser.benchmark.events.*`, a handler for the test interface
`io.jafar.parser.types.JFRExecutionSample` received 0 of 8000 events, with no error. Now a factory
is bound to a chunk's metadata class only when `globalHandlerMap` names its interface for that type
(handlers decide), and `handle` throws when an interface, or one its accessors return, would
decode a type the parser already decodes as another interface (`HandlerInterfaceConflictTest`,
`DiscoveredHandlerFactoryTest`). A map that keeps the first writer and drops the rest needs the
dropped writer told, or it is this bug again.

### A chunk's time span is not its events' time span

A chunk header gives a start and a duration, and it is tempting to read them as bounds on the
`startTime` of the chunk's events. Only one of them is.

> **Case file — the 14 heap samples a time filter lost.** Chunk skipping by start time first had
> two rules: skip a chunk that ends before the range, and skip one that starts after it unless a
> wanted type has a `duration` field (an event with a duration is written when it ends; a
> `jdk.ThreadSleep` was measured starting 2.5 s before its chunk). The second rule rested on one
> JDK 21 recording in which no event without a duration started before its chunk. `tck-test.jfr`,
> written by the Datadog profiler, refuted it: `datadog.HeapLiveObject` has no `duration` field,
> and its 14 events are stamped up to 36 minutes before the chunk they sit in, because the writer
> emits them when the chunk is finished, with the time of the allocation.
> `events/datadog.HeapLiveObject[startTime<=...] | count()` returned 0 instead of 14. It was caught
> by comparing every event type's filtered count with and without skipping
> (`TypePushdownTest.timeFilteredResultsEqualTheUnprunedReference`), not by any test written for
> the rule. Only the first rule remains, and `UntypedTimeRangeTest.noEventStartsAfterItsChunkEnds`
> checks its assumption on every recording the tests have.

Two more things about the same header:

- **Its duration is in nanoseconds, not ticks.** Across the 99 chunks of a JDK 21 recording with a
  tick frequency of 2.1e9, the duration equalled the distance to the next chunk's `startNanos`
  exactly, and 0.4762 of the distance in ticks. `ChunkInfoImpl` and the Go `ChunkInfo.Duration()`
  converted it as ticks until `ChunkDurationUnitTest` and
  `TestChunkDurationIsNanosecondsWhateverTheFrequency` pinned the unit; nothing had noticed,
  because the checked-in recordings tick at 1e9, where the two readings are the same number.
- **A property measured on one writer's recording is a property of that writer.** The JDK,
  async-profiler and the Datadog profiler all write JFR, and they stamp events differently.

### A path that parses is not a path that is read

`JfrPathEvaluator.evaluate` reads the root and the first segment of
`events/jdk.GarbageCollection/cause` — the event type — and returns whole events; the rest of the
path is honoured only by `evaluateValues`. Nothing fails: the query parses, rows come back, and they
even contain a `cause` column. jfr-shell's `show` picked the right method by counting segments;
`jafar-shell` called `evaluate` for everything, so for `events/`, `metadata/`, `constants/` and
`chunks/` a projected path printed every column of every row. Both shells now route through
`ShowShape.of`, and `ShellArtifactTest.projectedPathsMatchJfrShell` compares their JSON.

The same evaluator read `chunks/0/size` one way in `evaluate` (`0` is the chunk index) and another
in `evaluateValues` (`0` is a field of every chunk), so the projection found no field `0` and
returned an empty list — in jfr-shell too, where it had always printed `(no values)`. When two
methods interpret one path, check that they agree segment by segment.

### A fact about one chunk is not a fact about the recording

Metadata is per chunk: two chunks of one recording need not declare the same types, and the ids of
the types they share are chunk-local. Anything derived from metadata and kept "once per session" is
therefore one chunk's answer applied to all of them, and chunks are parsed in parallel, so which
chunk's answer it is depends on timing.

`TypedJafarParserImpl` kept the set of types reachable from the registered handlers in one field
of the chunk listener, computed by whichever chunk read its metadata first, and each chunk's
constant-pool filter was a lambda that read that field. In `tck-test.jfr` only the first of the two
chunks declares `jdk.GCHeapSummary`. When both chunks reached `onMetadata` together, the second
could store its set (no `jdk.types.GCWhen`) after the first had stored its own, and the first chunk
then skipped its `GCWhen` pool: `JFRGCHeapSummary.when()` returned `null` for all 1,892 events, with
no error. It showed up as `SharedParsingContextStressTest` failing on CI and passing on the re-run
of the same commit (`expected ... when=After GC ... but was ... when=null`, or the reverse when the
reference parse was the one hit). Locally it failed once in 78 runs on an idle machine, 4 times in
40 with the cores oversubscribed, and 5 times in 150 cold single parses under the same load. Even without the race only one chunk ever got a
filter. The set is now a local of each chunk's `onMetadata`, and `TypedChunkTypeFilterTest` pins
that every chunk has a filter answering from its own metadata.

Two things to take from it. A lambda that reads a field is not a snapshot: capture a local. And
when a test fails rarely, load the machine before concluding anything from a run of passes.

The block next to it had the same shape twice over, for build-time handlers. Registered
`HandlerFactory` instances were attached to metadata classes "once per recording", so only to the
chunk that read its metadata first; and the handlers `jafar-processor` generates kept the id of
each referenced type's constant pool in a static field, bound once from that same chunk. On a
two-chunk recording whose chunks give `test.Label` different ids, the second chunk's three events
reached the handler as `null` (no runtime handler to stand in: `jafar-processor`'s tests run
without `parser-codegen`). With the factories attached to every chunk, the chunk that had not
bound the statics read `label()` as `null` and `labels()` as an empty array. In both cases which
chunk came out right changed from run to run (the first chunk in 6 of 8 runs, the second in 2),
so one chunk's events were always correct. Factories are now attached to each chunk's metadata
classes, and a generated handler takes the pool's type id from its `Plan`, which is built per
metadata class and so per chunk (`GeneratedFactoryMultiChunkTest`). A handler generated before
this still reads its static ids, bound once per run: it is right on recordings whose chunks agree
on those ids, and wrong on the others until it is regenerated.

Two more nets hold this on a real recording (`tck-test.jfr`: `jdk.ActiveSetting` in both chunks,
`java.lang.Thread` id 176 in one and 22 in the other). `GeneratedFactoryChunkBindingTest` adds the
cases a single parse does not reach: a second `run()` of the same parser, which delivered 402
`null` events while the "once" was per parser, and a parse of another recording started from a
handler, which rebound the static ids for the whole JVM and left `eventThread()` `null` for 380
events of the outer parse. `BuildTimeFactoryWithRuntimeCodegenTest`, in a `codegenTest` source set
of its own, runs the same cases with `parser-codegen` on the classpath, where a chunk without a
factory is decoded by a run-time generated handler: the values are right and only the
implementation class says the build-time handlers are not in use, so the test records it.

### A pprof period is not the sampling rate, and a sample type's name is not its sampler

pprof's `period` and `period_type` read like "one sample every `period` units", so `value / period`
looks like a sample count. Go's mutex and block profiles write `contentions/count` with period
**1 whatever the sampling rate** (`runtime/pprof.printCountCycleProfile`), and each sampled
contention is already multiplied by the rate (`runtime.saveBlockEventStack`): at
`SetMutexProfileFraction(5)` the real fixture `go-mutex.pb.gz` holds 1,430 contentions for 286
sampled events. Read as counts, the compare called moves significant on five times the evidence
it had. Go's heap profile has the same trap with a byte period (`space/bytes` 524288) and scaled
`alloc_objects`.

The name is no more reliable: async-profiler's `jfrconv --wall` names its column `cpu/count`, the
same as `--cpu`, so a wall-clock profile reads as CPU, and its allocation column is `allocations`,
which a list of Go names (`alloc_objects`, `alloc_space`) does not recognise. Both were found only
by reading files the producers wrote; files built in a test say what the test's author believed.
The real profiles and how they were made are in `pprof-shell/src/test/resources/real/`.

---

## Before you trust a shape

- Print the value once, in the real path, with a real recording. Not the type — the value.
- If it comes from metadata, ask whether it means *declared* or *present*.
- If it is a count, ask what populated it and when. If it is a profile's value, ask whether the
  producer scaled it, and check with a file the producer wrote.
- If it is a string from a recording, assume it is wrapped until you have seen otherwise — and if
  it is a single-entry map from metadata, assume it is data.
- If a structure has a display form and a data form, you want the data form, and the display form
  will not tell you that you took the wrong one.
- If it is a column name, check it against a row before you sort or filter by it. Silence means the
  column was absent, not that the data was uninteresting.
- If it is a metadata class id, or a `MetadataClass` compared with `equals`, it is only meaningful
  inside its chunk; `equals` ignores field names and annotations. A failure that comes and
  goes across runs of a multi-chunk parse is per-chunk state shared between chunks until shown
  otherwise.
