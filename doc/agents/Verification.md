# Verifying a change

How to know a change works in this repository, and the case files that produced each rule.

Every rule here exists because something shipped — or nearly shipped — broken **while its tests were
green**. They are not general software advice; they are the specific ways this codebase fools you.

---

## R1. Type it into the built artifact

A user-facing command is not done until it has been typed into a built shell or a running server and
the output read. Not the unit test. Not the completer. The actual binary.

```bash
./gradlew :jfr-shell:shadowJar :jfr-shell-jafar:jar
mkdir -p /tmp/no-plugins
printf 'open rec.jfr\nas-query --dry-run which threads used the most CPU?\nexit\n' \
  | java -Djfr.shell.plugin.dir=/tmp/no-plugins -Djfr.shell.registry.remote=false \
      -Djfr.shell.backend.jars=jfr-shell-jafar/build/libs/jfr-shell-jafar-0.0.0-SNAPSHOT.jar \
      -jar jfr-shell/build/libs/jfr-shell-*-all.jar
```

**The shadow jar does not contain the jafar backend.** Without those three flags the shell installs
the *released* `jfr-shell-jafar` from Maven Central into `~/.jfr-shell/plugins` and runs that, so a
change to anything under `jfr-shell-jafar/` is not what you are typing into. With them, the log
says `Local backend override: …/jfr-shell-jafar-0.0.0-SNAPSHOT.jar`; check for that line. (When no
override is given, `PluginManager` also picks a SNAPSHOT under `~/.m2/repository/io/btrace` that is
newer than the installed version: a `./gradlew publishToMavenLocal` you forgot about is a third
backend you may be running.)

A development (`-SNAPSHOT`) jfr-shell now says when this has happened. If the `jafar` or `jdk`
backend it selected reports a different version, it prints to stderr, before the prompt:

```
Warning: this jfr-shell is a development build (0.0.0-SNAPSHOT) but its 'jafar' backend is version 0.29.0, not the one built with it. …
```

That line means everything typed into that shell ran the release. The warning is a backstop, not a
replacement for the flags above: it compares versions, so it cannot tell a stale SNAPSHOT jar from a
fresh one. Each backend reads its version from the manifest of the jar it was loaded from: the shell
loads every plugin jar through one class loader, where a package shared by two jars (both backends
live in `io.jafar.shell.backend.impl`) takes the manifest of whichever jar defined it first, so
`Class.getPackage()` there names the wrong jar's version (#267). Released backend jars up to 0.29.0
still read it that way: next to a built `jdk` jar, a released `jafar` plugin reports the `jdk` jar's
version and the warning stays silent. `jafar-shell` bundles the backend built with it and uses that
one even when a released plugin is installed (its `backend` command reports `Version: dev`), so its
shadow jar needs no flags.

> **Case file — verifying 0.29.0.** Fixing `crossref` in `JafarSources`, every
> built-jar check — "works on a real recording", "a corrupted real recording still prints the clean
> numbers", "the race reproduces on my commit and on its parent" — ran the released 0.29.0 backend
> the shell had fetched on its first start. One conclusion was false and went into this file as a
> case file and into a suggested follow-up task; the other two were right only because the code
> they were about had not changed in the way the claims assumed — the code under test was never
> run. It surfaced only because a
> redesign that had to change the numbers (1047 → 196) printed exactly the old ones. Unit tests
> were never affected: Gradle puts `project(':jfr-shell-jafar')` on the test classpath.

> **Case file — "identical to the unmodified build".** A parser change was checked by running
> `constants/jdk.types.StackTrace | crossref()` in a jar built from the change and in one built
> from its parent, and diffing the output: identical, so nothing had moved. Both jars loaded
> `io.jafar.parser.*` from the build, which the plugin loader takes from the shell jar first, but
> `JafarSources` from the released 0.29.0 plugin, so the diff compared one release's counting with
> itself. Its "16538 entries" were the released backend counting an entry once per checkpoint; the
> code under test said 622. A before/after comparison proves nothing about the parts both sides
> took from the same place.

`--tui` (both shells) is a full-screen app on the system terminal and ignores piped input. Drive
it through a pseudo-terminal with [`tools/tui_drive.py`](tools/tui_drive.py). The script types each
line and Enter, and writes the rendered screen after each command to `<out>/<n>.txt`:

```bash
mkdir -p /tmp/tui && python3 -I doc/agents/tools/tui_drive.py /tmp/tui \
  java -jar jafar-shell/build/libs/jafar-shell-*-all.jar --tui rec.jfr -- \
  'constants --limit 2' 'help constants'
```

The tip line keeps redrawing, so the screen never goes quiet. Each command therefore waits out the
script's 90-second cap; run it in the background for more than a few commands.

> **Case file — `set llm.backend = ollama`.** This command appeared in five documents, in the help
> text, in `llm status`'s own advice, and in tab completion. It had never been run. The shell
> answered `Invalid variable name: llm.backend`, because `set` validates names against
> `[a-zA-Z_][a-zA-Z0-9_]*` and a setting is dotted. Every test passed, because every test called the
> completer or the config directly. Tab completion was *offering names the shell would then refuse*.

> **Case file — `as-query` in the interactive shell.** Every `LlmCommandsTest` was green against a fake
> host while it answered "No query evaluator available for this session" in the real shell.
> The fake host was never the thing that was broken.

> **Case file — filtered metadata, stale selection.** Loading a later-chunk type directly through
> the TUI adapter passed, but searching for `test.metadata.Late` in the built TUI and pressing
> Enter still opened `java.lang.Class`: the sidebar filter hid the old selection without moving
> it to a matching row. The metadata E2E now types the sidebar search and both Enter keys through
> the real key handler before asserting the late type's fields and annotations.
> Review then caught the inverse: clearing a successful filter left `selected=49, scroll=0`,
> while canceling a no-match search left `selected=-1` in a populated list. Three further key-handler
> regressions fail before the fix and cover backspacing, canceling live search, and dismissing a
> confirmed filter. Route filter removal through the same selection/scroll normalization as filtering.

**Corollary:** offering something in completion, documenting it, or printing a confirmation are not
evidence that it works. Confirmation messages lie — see R3.

| Variable stores | the global `VariableStore` and every open session's store: `set` can copy a lazy variable into any of them, so session close, `invalidate` and `unset` must reach all of them, in both shells (`Shell.closeSession`, `CommandDispatcher.forgetSession`) |
| `show` of a variable | the whole-variable path and the substituted-query path: flags (`--limit`, `--format`) are substituted on both, and a jar test runs each with a variable-valued flag |

When adding a capability, list every implementation of the interface and every dispatcher that could
reach it, then check each one. Write the list down; do not do it from memory.

In this repository the recurring multiplicities are:

| Axis | Instances |
|---|---|
| Shells | `jfr-shell` (`CommandDispatcher`) and `jafar-shell` (`unified/Shell`); `jafar-shell --tui` runs `CommandDispatcher` again, with a module evaluator for heap dump, pprof and OTLP sessions |
| JfrPath execution | via `JfrSelector` when supplied; via `JfrPathEvaluator` directly when not |
| LLM backends | `llm-anthropic`, and `llm-openai`'s `openai` + `ollama` profiles |
| Untyped parsers | Java (`parser-core`) and Go (`go-parser`) — see the [parity rule](../../AGENTS.md#rules) |
| Java untyped value paths | generic `EventStream` (what `UntypedJafarParser` uses when `parser-codegen` is not on the classpath, with `-Djafar.codegen=false` / `-Djafar.untyped.generated=false`, or inside a GraalVM `native-image` JVM) and generated `EventStreamGenerated` (`parser-codegen`; what `UntypedJafarParser` uses otherwise, `UntypedJafarParserImpl.usesGeneratedReader`) — held equal by `GeneratedUntypedParityTest` |
| Typed decode paths | build-time `HandlerFactory` (`jafar-processor`) and run-time generated handlers (`parser-codegen`). With both on the classpath a chunk the factory is not attached to is decoded by a run-time handler: right values, wrong path, no error. `:jafar-processor:test` runs without `parser-codegen`; `:jafar-processor:codegenTest` runs with it and asserts which implementation decoded each value |
| Query evaluators | JFR, Hdump, pprof, OTLP |
| Chunks | one parsing task per chunk on a pool of `availableProcessors` threads (`StreamingChunkParser`) — a one-chunk fixture exercises one of them |

> **Case file — two query paths.** `CommandDispatcher` runs JfrPath two ways. The LLM host adapter
> knew only the `JfrSelector` one; the interactive shell builds the dispatcher the other way. Fixed
> by `LlmHostAdapterTest`, which drives the adapter rather than a fake.

> **Case file — one backend family.** `llm.api-key` was read by `OpenAiCompatibleBackend` and
> ignored by `AnthropicBackend`, which asked `AnthropicOkHttpClient.fromEnv()` and inspected only
> the environment. The settings file worked for two of three backends. Found by testing the advice
> in the README, not by a test.

> **Case file — one shell.** `explain` was fixed in `jfr-shell` and left broken in `jafar-shell` in
> the same change, because the second dispatcher was not on the list.

> **Case file — a seam is a path too.** Extracting the analyses out of `jfr-mcp`, `JfrAnalyses`
> built its own `new JfrPathEvaluator()` instead of taking the injected one. It looks equivalent and
> is not: `ConsumeEdgeCasesTest` constructs the server with an evaluator that yields nothing, and an
> analysis holding its own real one ignored the double and read the recording. Injection points do
> not appear in a diff as changes — they appear as code that looks the same.

> **Case file — one chunk.** `Control.abort()` kept its flag in a `ThreadLocal`, and
> `StreamingChunkParser` parses each chunk on a pool thread, so an abort stopped only its own chunk.
> Five abort tests asserted an exact count and stayed green because `test-ap.jfr` was one chunk. On
> the two-chunk `tck-test.jfr` a handler aborting at its 5th event received 40,063 events with a
> 14-thread pool and 6 with a one-thread pool (the next chunk ran on the aborting thread and
> delivered one event before the flag was checked). The pool size comes from
> `availableProcessors`, so the same bug looks different on each machine: run both ends with
> `-XX:ActiveProcessorCount=1` and `=16`. A multi-chunk fixture costs nothing — a JFR chunk is
> self-contained, so a recording concatenated with itself is a valid N-chunk recording
> (`AbortProbe.fixtures`, Go's `TestMultipleChunks`). Constant-pool ids are chunk-local as well: key
> anything per id on (chunk, id).

> **Case file — one chunk's answer kept for every chunk.** `SharedParsingContextStressTest` failed
> once in a CI run and once in 18 local runs with `round 3 parse 0 (typed): chunk 1 differs from the
> reference first at index 0: expected … when=After GC … but was … when=null`. The order was
> right and the value was not, so neither the test's per-chunk bookkeeping nor the shared
> `ParsingContext` was involved. `TypedJafarParserImpl`'s listener computed the set of types its
> handlers reference from a chunk's metadata, `if (referencedTypes == null)`, into a field shared
> by the chunk threads, and the type filter that decides which constant pools are indexed read
> that field each time it was asked. Chunk 2 of `tck-test.jfr` (a different producer) declares
> neither `jdk.GCHeapSummary` nor `jdk.types.GCWhen`. When both chunk threads found the field
> unset and chunk 2 wrote last, chunk 1 skipped its `GCWhen` pool and all 1,892 `when()` values
> were `null`, with no error. Forcing that interleaving with two latches gave 1,892 nulls in 3 of 3
> runs. The set is now a local of each chunk's metadata callback. Three things to keep: **when a
> comparison fails, read which side of it is wrong before suspecting the harness** (the message was
> lost the first time because a later run overwrote the JUnit XML; loop to the first failure and
> copy the report); **a lambda that reads a field is not a snapshot of it**; and **anything derived
> from one chunk's metadata belongs to that chunk**, since the other chunks of a recording need not
> declare the same types. `TypedTypeFilterChunkRaceTest` lines the two chunk threads up at the
> computation and fails in 30 of 30 runs on the old code, at `ActiveProcessorCount` 1, 4 and 16.

> **Case file — two modes of one shell.** `unified/Shell` gained a terminal-free script mode with
> a private constructor taking `out` and `err` — the same names as its fields. The anonymous
> `CommandDispatcher.IO` built inside that constructor captured the *parameters*, which are `null`
> at the prompt (the terminal's writer is used there), so `metadata --summary` typed at the
> jafar-shell prompt failed with `Cannot invoke "java.io.PrintWriter.println(String)" because
> "this.val$out" is null` for the whole life of the PR. Every check of the JFR commands, by hand
> and in `ShellArtifactTest`, ran them through `jafar-shell script`, where the parameters are set.
> A merge brought in tests that type them at the prompt, and those caught it. Script mode and the
> prompt are two paths; a constructor parameter must not share a name with a field that code in
> the constructor reaches.

A failure path that loses the failure is a fallback too. A command handler that prints an error and returns normally must record it through the shell's error channel ([Shells.md](Shells.md#scripting-is-shared-one-implementation-four-front-ends)); a `finally` must not run completion callbacks (`onArrayEnd`, `onComplexValueEnd`) on the failure path, where they can throw and replace the original exception. Check: the test that makes the operation fail asserts the original exception type, or the script's stop-on-error summary, not only that something failed.

A `catch` that substitutes a default, a literal that stands in for a real value, a lookup that
returns `null` and is quietly tolerated — each turns a loud failure into a wrong answer. Either
report what happened, or make the failure impossible.

Prefer reporting **where a value came from**. `llm status` does this per setting
(`LlmConfig.sourceOf`) precisely because a stale environment variable shadowing a settings file
looks identical to the file not being read at all.

> **Case file — `20.0`.** `set llm.max-rows = 20` coerced the value to a double. `LlmConfig` then
> did `Integer.parseInt("20.0")`, caught `NumberFormatException`, and returned the default. The
> shell printed `Set llm.max-rows = 20.0` and `llm status` went on reporting `50`. Two confident,
> mutually contradictory messages and no error anywhere.

> **Case file — the answer was in hand and thrown away.** Both LLM backends read `finish_reason`
> into `LlmResponse.stopReason` and *nothing consumed it*. A reply truncated mid-thought reported
> only "No query could be extracted from the model's reply", with the token count that would have
> explained it printed on the next line. A field you capture and never read is a fallback in
> disguise.

> **Case file — crossref, and the layer under it.** `JafarSources.crossref` decoded every event
> and pool entry inside `catch (Throwable ignore) {}`: a corrupted recording printed reference
> counts as if complete. It now fails naming type, chunk and position (`CrossrefDecodeFailureTest`,
> a JMC-written fixture with one string encoding byte set to `0x7f` in an event, and a pooled
> entry whose string reference points at an id the string pool lacks). Until btraceio/jafar#135 the
> layer under it hid the same byte flipped in a pooled string: `ParsingUtils.skipUTF8` skipped the
> unknown id as an empty string while `CheckpointEvent` indexed the pool, the next entry misread
> as `Unknown type ID 3`, and `CheckpointEvent` logged a WARN and abandoned the rest of the
> checkpoint, so on a real JDK 25 recording `constants/jdk.types.StackTrace | count()` printed the
> WARN and a number. Since #135 indexing fails instead, and since #150 the top-level message carries
> the cause, so both commands now print `Error occurred while parsing JFR recording: Constant pool
> jdk.types.Bytecode, index 227: Unexpected string constant id: 127` — the entry that was
> corrupted. (An earlier version of this case file said crossref printed the clean numbers; that
> was the released backend — see R1.)

> **Case file — sixteen releases of a lie.** `McpServerFactory.SERVER_VERSION` was the literal
> `"0.10.0"`. Every release from 0.10.0 through 0.26.2 told MCP clients it was 0.10.0. Now read from
> the jar manifest's `Implementation-Version`, which the shadow-jar build stamps, so it cannot drift.

> **Case file — a whole decode path behind one `catch`.** `EventStreamGenerated.onEvent` caught
> every `Exception` and returned the delegate's answer, which with no delegate is `false`, and
> `StreamingChunkParser` treats `false` as "skip the rest of the chunk". Behind it, the generated
> untyped path was broken four ways at once: generation recursed to `StackOverflowError` on any
> array field, threw `Unsupported field type` on simple types, emitted `Character.valueOf(short)`
> (`NoSuchMethodError`) for `char`, and the deserializer cache was keyed by chunk-scoped type id, so
> a later chunk decoded with an earlier chunk's deserializer. None of it was visible: on
> `tck-test.jfr` the path delivered 16,095 of 67,657 events, with whole types (`jdk.GCHeapSummary`,
> 1,892 → 0) silently gone. Each fix only exposed the next failure once the `catch` stopped hiding
> it. The net that found them: decode the same recording through the generic reader and the
> generated path and compare **counts per event type** and values (`GeneratedUntypedArrayParityTest`,
> `GeneratedDeserializerCacheTest`); after the fixes both strategies deliver 67,657 events in all 78
> types. The `catch` is gone too: every failure, I/O included, now fails the parse naming type,
> chunk and position - a read failure as `EventDecodingException` (as on the generic path, with the
> same opt-in `onDecodeError` skip), a generation failure as `GeneratedDeserializationException` -
> pinned by `GeneratedUntypedParityTest.deserializerFailureFailsTheParseNamingTheEventType`. When a listener
> method returns `boolean`, a `catch` that returns is a control-flow decision, not error handling.

> **Case file — half an event, then silence; or half an event, then a crash.** `EventStream.onEvent`
> (what `UntypedJafarParser` always uses), and its benchmark-only twins `EventStreamLazy` and
> `EventStreamBaseline`, handed the half-built map to the handler from a `finally`, then, for an
> `IOException`, returned `!abort && delegate != null && ...`: `false` with no delegate, which
> `StreamingChunkParser` reads as "skip the rest of the chunk". Twenty events in one chunk, event 7's
> string encoding byte set to `0x7f`: the handler got events 0–6, event 7 without `label`, and
> nothing else, and `run()` returned normally. With a `withParserListener` delegate the same failure
> was ignored and all 20 arrived, event 7 still half-built. The first attempt to reproduce it hit a
> different path: the JMC writer pools event strings, so the marker bytes were in the
> `java.lang.String` constant pool; that error surfaces as a `RuntimeException` from
> `MutableConstantPool.get`, which was not caught, so the parse *failed* (after delivering the
> partial map). Same bug, opposite symptom, decided by which byte was corrupted. Now
> `EventDecodingException` names type, chunk and position, and nothing is delivered half-built;
> pinned by `EventDecodeFailureTest` (7 of 8 fail on the old code). **When you corrupt a fixture to
> reach a code path, read the stack to confirm which path it took before reasoning from the
> outcome.**

> **Case file — a skip that guesses.** Both untyped parsers skip constant pool entries to index
> them, and both skipped a string whose encoding id they did not know as if it had no payload
> (Java `ParsingUtils.skipUTF8`, Go `skipString`: `default: // unknown ids carry no payload`). One
> bad tag byte therefore moved every later entry of the checkpoint: in a Go test pool of "one",
> "two", "three" with entry 2's tag corrupted, entry 3 was decoded from inside "two" and failed
> with `unexpected string constant id: 116` (`'t'`). And a reference that then found no entry
> read as `null`, so in skip mode later events quietly lost strings. Found only because a
> skip-mode test asserted the *next* event's value, not just that the bad one was reported. Both
> now refuse unknown ids and report dangling string references (`EventDecodeFailureTest`
> `CONSTANT_POOL`/`DANGLING_STRING_REF`, Go `TestCorruptedPoolStringIsReportedNotMisaligned`).
> **A skip routine's default branch is a fallback too: if it cannot know the length, it must fail.**

> **Case file — the cause three wrappers down.** Once a corrupted pool failed the parse, both shells
> said so in the same words for every cause: a real `settings=profile` recording with one pooled
> string's `0x03` set to `0x7f` gave `Error: Error occurred while parsing JFR recording` in
> `jfr-shell` and `Query error: Error occurred while parsing JFR recording` in `jafar-shell`. The
> reason was in hand: chunks are parsed on worker threads, so it reached `run()` as chunk task →
> future → `RuntimeException("Failed to process chunk")` → `IOException`, and both shells print
> only `getMessage()` of the outermost one. `StreamingChunkParser` now appends the most specific
> message in the chain that still contains the root cause's, so both shells print `… JFR
> recording: Constant pool jdk.types.Symbol, index 16778023: Unexpected string constant id: 127`.
> Pinned by `ParseErrorMessageTest` on `NodePoolFixture`. **A failure is only reported once its
> reason reaches the reader; check what the prompt prints, not what the stack trace holds.**

R4 covers every command a change commits, not only prose: a `package.json` or Gradle script, a gate script and a CI step must each have been run on the final tree, with the result stated (R8). A gate script that nothing invokes (no npm script, no CI job, no row in [Gates.md](Gates.md)) is not a gate; wire it or delete it. Check: run each script the diff adds or edits (`npm run <name>`, `scripts/<gate>.sh`), and grep `.github/workflows/` for every new gate script.

Commands in a README or tutorial are executed by people. Run them, in a clean environment, before
committing them.

> **Case file — the `ant` install.** The docs sent someone to `brew install anthropic/tap/ant`. The
> tap owner is `anthropics`, plural, so Homebrew reported "Repository not found". The natural
> fallback, `brew install ant`, installs **Apache Ant**, an unrelated Java build tool that installs
> cleanly and then has no idea what `auth login` means.

> **Case file — the snippet that could not run.** A README block wrote a key to
> `~/.config/jafar/llm.properties` without `mkdir -p`. Testing it in a scratch `HOME` caught it —
> and testing the *advice* it gave uncovered R2's Anthropic key bug.

> **Case file — the shebang that was only ever read.** `Scripting.md` and four shipped example
> scripts start with `#!/usr/bin/env -S jbang jfr-shell@btraceio script -`. Executed, the kernel
> runs `jbang jfr-shell@btraceio script - ./analyze.jfrs app.jfr`: `-` read the caller's stdin
> (nothing ran, exit 0) and `$1` was the script's own path, so with the script piped in, `open $1`
> failed with `Invalid JFR Magic Number: 23212f75` (`#!/u`) — followed by "Script executed
> successfully: 2 commands", because reported errors were not counted. Every example had only
> been run as `jfr-shell script <file>`. Found by putting a stand-in `jbang` on `PATH` and running
> the file through a real `#!` line; `ShellArtifactTest.shebangInvocationRunsTheScript` now passes
> the kernel's argv.

When you verify a doc command, verify the claim too: asset names were checked with `curl -o /dev/null
-w "%{http_code}"` rather than assumed, which is how "there is no macOS release tarball" became a
fact worth writing down.

## R5. Prove the test fails without the fix

A regression test that has never been seen to fail is an assumption. Revert the fix, run the test,
watch it fail, restore.

```bash
cp src/.../Fixed.java /tmp/new && git stash push -- src/.../Fixed.java
./gradlew :module:test --tests "...NewTest"     # must FAIL
git stash pop
```

Record the result in the commit message. `SetLlmSettingTest`: **6 of 7 fail** against the previous
dispatcher; the seventh is the guard that ordinary variables still behave, and passes both ways,
which is exactly what it is for.

> **Case file — an assertion that the wrong answer satisfies.** `MapVariablesTest` checked
> `output.contains("Port: 5432")` for `set config = {"db": {"port": 5432}}`. The shell printed
> `Port: 5432.0`, which contains the expected string, so the test was green for the whole life of
> map literals. The cause was one line in the map parser, `return isDouble ? Double.parseDouble(s)
> : Long.parseLong(s);` — a conditional with a `double` and a `long` operand promotes both to
> `double` ([JLS 15.25.2](https://docs.oracle.com/javase/specs/jls/se21/html/jls-15.html#jls-15.25.2)),
> so every integer in a map was a `Double`. Found only when a new test compared the parsed value
> itself (`assertEquals(1L, ...)`). When the expected text is a prefix of a plausible wrong one,
> assert the value, or assert the wrong one is absent; `doc/parser/MapVariables.md` had been
> promising `5432` all along.

> **Case file — when "fails without the fix" means "never returns".** `MalformedRecordingTest` pins
> inputs on which the unfixed parser does not throw but spins: a chunk header declaring size 0 left
> the chunk loop re-reading the same header forever, in a thread no interrupt reaches. Stashing the
> fix and running the test task the usual way did not produce a red test, it produced nothing — two
> runs, 15 and 7 minutes, both killed by `timeout` (exit 124) with no JUnit XML written, because the
> test JVM could not finish. What worked: build the unfixed classes once, keep a copy, and replay
> the inputs against both copies from a throwaway `main` that gives each input a few seconds on a
> daemon thread and prints the root cause or `HANG`:
>
> ```bash
> git stash push -- parser-core/src/main && ./gradlew -q :parser-core:compileJava \
>   && cp -r parser-core/build/classes/java/main /tmp/unfixed; git stash pop
> java -cp /tmp/unfixed:<slf4j jars>:<dir of the replay class> Replay <inputs>   # before
> java -cp parser-core/build/classes/java/main:...           Replay <inputs>   # after
> ```
>
> The table that printed (`chunk size 0 -> HANG` before, `IOException: Chunk 1 at offset 0 declares
> size 0` after) is the R5 record. If the bug is a hang, do not revert-and-run the suite: the
> suite's own timeout is the only thing that will ever report.

## R6. Compare failure sets by name, never by count

A count that stays the same can still hide a swap. Until the test recordings were generated by the
build (`test-recordings`), any environment that could not fetch them from Dropbox had 174 standing
failures across the parser, shell and MCP suites (126 in jfr-shell alone), all missing files, not
logic errors. Those are gone, but standing failures remain where nobody runs the tests: jfr-mcp's
integration set (`-DenableIntegrationTests=true`, not run by CI) has 27, stale tests that call
`JafarMcpServer` methods by reflection that no longer exist.

```bash
./gradlew :jfr-shell:test --rerun-tasks
scripts/failing-set.sh > /tmp/fail_now.txt
diff /tmp/fail_base.txt /tmp/fail_now.txt && echo "zero new failures"
```

`scripts/failing-set.sh` prints the named failing set from the JUnit XML reports (test, test8,
endToEndTest, or a flat directory of downloaded reports); CI publishes the same named set as an
artifact and in the run summary of every PR. Record the baseline **before** you start changing
code. Report both numbers — total tests and the named failing set — so a reader can tell growth
from regression.

> **Case file — the diagnose deadline between green and failure.**
> `McpJfrTransportTest.jfrDiagnoseReturnsReport` failed on every run while every sibling passed.
> Not flaky, not environmental, not a hang: `jfr_diagnose` (default `depth=full`,
> `includeAnalysis=true`) legitimately re-parses the whole recording for each of its six
> sub-analyses. A warm full untyped parse of the 2.2 MB test recording measures 0.45–0.73 s
> (0.53–0.73 s with the coverage/mocking agents attached — their probes show up directly in the
> profile as `$jacocoInit` in the parse loop; agents cost 15–40 % measured paired), and diagnose
> makes ~10–12 such passes: 13–21 s under load, versus a 15 s harness deadline. Heap (unchanged at
> 8 GB), GC (longest pause 26 ms) and logging (parser at WARN in both contexts) were ruled out with
> data before anything was touched; three green runs under a raised deadline settled slow-not-hung.
> The fix was one number (deadline 15 s → 60 s). Two habits to keep: **classify a slow test by
> measuring its actual response time under a raised deadline before calling it flaky** — three
> measurements beat three hypotheses — and **when a harness advertises an override in its own
> failure message (`-Dmcp.test.timeout.ms`, "raise if the machine is loaded"), forward it from the
> Gradle task**: advice that the build silently ignores is R3's fallback in disguise.

> **Case file — allocation counts that moved with warm-up.** Reviewing the JFR-constant
> unwrapping, `ThreadMXBean.getThreadAllocatedBytes` around `TableFormatter.formatTable(rows, 50)`
> over a million 8-column rows, after **3** warm-up rounds, reported the no-unwrap baseline at
> 142,224 bytes and the harness's copy-free view at 24 MB. After **15** rounds the same harness
> measured 32,142,248 bytes and 56 MB, identically on three runs — about 226 times the baseline
> figure that had been quoted. The JIT's escape analysis had been removing per-row iterator and
> wrapper allocations in the short-warmed run, and the figures went into a review before anyone
> looked twice; the correction then misattributed a number from a *different* harness and view
> implementation (96 MB, the production view) to "the same code". The ranking held throughout —
> in one harness, 15 rounds: eager copy plus table 524 B/row, production view plus table 96 B/row,
> table alone 32 B/row — the magnitudes did not. Warm up well past the point the number stops
> moving, run at least three times, put the old and new code **in one harness** with the same
> warm-up (a harness that measures "the old way" through a library call silently measures the new
> way once the library changes), and label each figure with what it includes. An allocation bound
> in a test wants a margin wide enough for that variance, measured cold, as the test runs:
> `ShellArtifactTest.tableOfALargeJfrResultDoesNotCopyItsRows` allows +200 B/row over the plain
> table, where the view measured +40 to +88 and a copy +322 to +348.

## R7. One source of truth for any list two places must agree on

If a list is duplicated, the copies will disagree, and the disagreement will be invisible until a
user hits it.

> **Case file — the `llm.*` settings.** `ShellCompleter` held a private `LLM_SETTINGS` table; `set`
> validated against a regex that matched none of them. They are now
> `io.jafar.shell.core.llm.LlmSettings` in `shell-core`, read by the completer, the `set`
> validation, and the error message that lists valid names.

Where a shared constant is impractical, write a test that reads the other source and fails on drift —
`ShellCompleterLlmTest` parses `LlmConfig.java` for `llm.*` keys and fails if completion does not
offer one.

## R8. Say plainly what you did not verify

An honest gap is useful; a silent one is a trap. `doc/plans/llm-in-the-shell-handoff.md` §6 and the
"What is not verified" section of the LLM PR exist for this.

Two standing gaps in this area:

- **No hosted LLM provider has ever been called from this repository.** Tests must not spend
  someone else's money. `LlmCommandsTest` pins `llm.backend` to a non-existent id so a machine with
  `ANTHROPIC_API_KEY` set cannot make a live billable call during the suite.
- **Flake is a diagnosis of last resort.** A CI failure that did not reproduce in 13 local runs was
  not declared flaky; instead `assertSuccess` was made to include the response in every message and
  12 unasserted setup calls were asserted, so the next occurrence names its own cause.

> **Case file — `Index 292 out of bounds for length 292`.** A jar test running `metadata --summary`
> on `tck-test.jfr` failed once in four runs; the same command passed every time by hand. The
> numbers were the clue: index equal to length is what `HashMap.keysToArray` throws when the map
> holds more entries than its `size` counter, and that happens when two threads `put` into a plain
> `HashMap`/`HashSet` and one `size++` is lost. `StreamingChunkParser` parses chunks on a pool, so
> `JFRSession`'s `onMetadata` filled its type sets from two threads for this two-chunk recording.
> A test constructing the session 300 times caught it in three runs of three (`284` entries iterated
> against `size() == 301`, or the overrun itself); a lock around the collection fixed it. The lock
> left `getMetadataTypeIds()` to whichever chunk wrote last — type ids are chunk-local (`boolean`
> is 225 in one chunk of this file and 4 in the other) — so the collection is now kept per chunk and
> merged in chunk order, and `JFRSessionDeterminismTest` asserts the answer never varies. Two
> lessons: an intermittent failure is a symptom with a cause, and **any parser callback can run on
> several threads at once** — check what it writes.
>
> The same test then failed once more locally, output not captured, and on CI with its output in
> the JUnit XML: stderr held `Parsing... 40%` … `Complete... 100%`. `HeapSession`'s
> `DelayedProgressReporter` prints progress only once a parse outlasts a delay, so "stderr is
> empty" held on a fast machine and not on a loaded one. **An assertion about output that depends
> on timing is itself timing-dependent**; assert what may not be there (errors), not that nothing is.

## R9. Inspect the payload, not the exit status

A command that succeeds has not told you it did the right thing. Read what actually went out or came
back: the bytes on the wire, the rows the model received, the JSON the tool returned.

Every bug in [DataShapes.md](DataShapes.md) survived a green test run, and each was caught the same
way — by looking at a value rather than at control flow.

> **Case file — the redaction that looked like it was working.** Driving `ask` against a stub
> and reading what the stub received showed:
>
> ```
> count   key
> 8519    {string=<redacted>}
> ```
>
> Class names were being redacted because the parser's wrapper has an inner key named `string`. The
> command succeeded, the rows arrived, the redaction ran. Only the payload showed it was wrong — and
> the same read showed a `Finding`'s own description being redacted too, which is Jafar's prose, not
> recording content.

> **Case file — the empty field list.** The field-metadata feature "worked": the model got labels
> and descriptions. Dumping what the stub received showed every `fields:` line missing, because the
> code read the display list rather than the structured one.

> **Case file — metadata depends on the backend's shape.** The JDK backend supplies `label` and
> `description` directly, while Jafar supplies rendered `@Label(...)` / `@Description(...)`
> annotations. Reading only the latter sent `test.metadata.Late` to the model without its
> `Late metadata event` label. `JdkMetadataEndToEndTest` catches this in the HTTP request body;
> it also checks the subsequent nested fields and the exact `count` result sent back to the model.
> A separate assertion in the real browser caught bare `@Label` / `@Description` strings with
> their values discarded; annotation rendering must retain those values for the TUI too.
> The unified shell must delegate to the same enrichment: its host's default methods otherwise
> silently reduce both metadata requests to bare names.

> **Case file — a comparison of a thing with itself.** `BuildTimeHandlerBenchmark` compared
> build-time handlers with runtime-generated ones through method pairs such as
> `parseWithRuntimeGeneration` / `parseWithBuildTimeGeneration`. The two methods of each pair
> were the same code, and the typed parser uses every factory `ServiceLoader` finds, so every
> "runtime" method ran the build-time handlers. Nothing failed: the methods returned numbers, a
> recorded report gave the pair 0.187 and 0.189 ops/s, and `BuildTimeBenchmarks.md` published
> "sample results" of +23% throughput and −24% allocation that the class could not have produced
> (it reports ops/s, never MB/s or single-shot ms). Meanwhile the two `parseWith*` methods had
> stopped running at all: a benchmark interface declared `java.lang.ThreadGroup` where recordings
> have `jdk.types.ThreadGroup`, and the generated handler refused it. What found it was printing
> `event.getClass()` inside the measured parse: `JFRExecutionSampleHandler` for both. The
> benchmark now records the decoding class during measurement and fails a trial whose class is not
> the one its `decoder` parameter names. **A comparison is only evidence once each side has been
> seen to run the thing its label names.**

When a model is the consumer, this is the only way: it will use whatever it is given and produce a
fluent answer either way. A plausible answer drawn from redacted data is indistinguishable from a
good one unless you looked.

## R10. Before a refactor, establish the net — and prove it fails

Find out what actually covers the code you are about to move, in *this* environment. Not what exists
in the repository; what runs.

> **Case file — nineteen hundred lines with nothing watching.** `jfr_use`, `jfr_tsa` and
> `jfr_diagnose` are exercised only by `McpJfrTransportTest`, which cannot run without the binary
> recordings `get_resources.sh` downloads and is one of this environment's standing failures (no
> longer: the build generates the recordings now, so it runs everywhere), and by
> `McpEndToEndTest`, a separate task. Moving them on a green `./gradlew :jfr-mcp:test` would have
> been a guess dressed as a refactor. `JfrAnalysesCharacterizationTest` was written first, against a
> synthetic recording so no download is needed, and pins the keys callers bind to rather than
> numbers that depend on the recording.

Then prove the net closes: change the thing it is supposed to notice and watch it fail. Renaming
`capabilityGaps` to `capability_gaps` failed exactly one test and no others. A net that has never
failed is an assumption, and R5 applies to safety nets as much as to fixes.

Hold behaviour fixed while moving code, because the net is only a net if the answers are identical.
Two things that are invisible in a diff and change the answer:

- **A type that crosses a boundary.** `SessionInfo.id()` is an `int` and the MCP result has always
  carried a number; declaring the new record's field `String` would have changed the JSON without
  failing anything that runs here.
- **An injected dependency replaced by a constructed one.** See the seam case under R2.

A refactor that removes a JSON round trip, a duplicated helper or a copied constant is worth doing
on its own — `diagnose` serialised five sub-analyses to JSON and parsed them back — but do it as a
step you can point at, not mixed into the move.

## R11. Split cursor arithmetic that mixes a field with a side-effecting call

In an expression like `pos + readLen(end)`, Java evaluates the left operand first
([JLS 15.7.1](https://docs.oracle.com/javase/specs/jls/se21/html/jls-15.html#jls-15.7.1)): `pos`
is captured **before** `readLen` runs and advances it. A cursor parser full of `pos = …`
assignments makes this easy to write and invisible in review — it reads as ordinary arithmetic.
Read the side effect into a local first, then compute with it; never let one expression both read
and move the cursor.

> **Case file — pprof submessage ends short by the len varint.** `PprofReader` computes each
> submessage end as `int msgEnd = pos + readLen(end);` — the intended `readLen`-then-`pos + len`
> collapsed into one expression, so `msgEnd` was short by the length prefix (usually one byte).
> Valid Go-generated profiles threw `java.io.IOException: Truncated protobuf: varint extends past
> message end` from `parseLabel`, while every `PprofParserTest` stayed green: `MinimalPprofBuilder`
> always emits labels and lines as the *last* field of the enclosing message, so a short or
> over-drifted cursor skips nothing the test could see. The same rewrite had already hidden one
cursor bug behind the same fixture — a "simplified" `pos += len` after a sub-parser that owned the
cursor — caught only when the JMH benchmark (real profiles, fields after submessages) failed with
> `Cannot skip unknown wire type 4`. Locked by `fieldsAfterSubmessageAreParsed`, which hand-encodes
> location-id, value and isFolded fields *after* nested submessages — a shape the builder cannot
> produce.

**Corollary:** a fixture that can only emit one field order is not a net for cursor bugs; parse data
> with submessages in the middle, and keep a real-profile parse in the loop (benchmark, integration
> test) as the backstop.

---

## R12. Time the reader of a structure, not only the code that builds it

A change to what a parser hands out (a list class, a map, a lazily filled field) has two costs:
building it and reading it. A parse benchmark sees the first. The second is paid by every query,
on every pass, and it can go the other way: the JIT drops an iterator and a box only at a call
site that sees one or two classes, so a third list class behind the same `List` field can make
every loop over that field allocate. Put the consumer's loop in the same benchmark as the parse,
written the way the consumer writes it, and read its allocation as well as its time.

> **Case file — primitive lists that made queries 2.6x slower.** Rewriting `OtlpReader`, the boxed
> `List<Long>`/`List<Integer>` of a sample (`List.copyOf`) were replaced by lists over `long[]` and
> `int[]` for three elements and more, keeping `List.of()` and `List.of(x)` below that. The parse
> of the 13.9 MB real-file corpus fell from 29.5 to 24.5 ms and its allocation by 12%: kept, on
> the parse numbers. The loop `otlp-shell` runs per sample (`for (long v : sample.values())`, the
> same over the attribute and location indices) went from 2.3 ms and 6.35 MB a pass to 5.9 ms and
> 14.6 MB: the fields now held three classes (`ListN`, `List12`, the new one). One class for
> every size, the empty list included, with its own iterator, took the same loop to 1.55 ms and
> 0 bytes. A separate class for the one-element case, tried later to save memory, brought 3.5 MB
> a pass back; one class with two shapes inside (a number, or an array) kept both. Numbers:
> `otlp-parser/bench/2026-12-12/REPORT.md`; the loop is `OtlpParseBench.consume`
> (`./gradlew :otlp-parser:bench`).

**Corollary:** "immutable list" is not one thing to the JIT. When a model's lists come from more
than one factory (`List.of()`, `List.copyOf`, a custom class), count the classes a consumer's call
site can see before adding one.

---

## Keeping this file honest

**This file is part of the work, not a record of it.** Every rule here was paid for once; the point
is not to pay again. That only holds if it grows when something new is learned and stays trustworthy
when something changes.

Add a rule when a bug **cost more than one attempt to find**, or when you were **confidently wrong
about a cost or a risk** — those are the two shapes that repeat. A one-line fix you spotted
immediately is not a lesson.

Every rule needs a **case file**: what actually happened, with the real error text, the real numbers,
the real command. A rule without one degrades into advice, and advice is ignored. If you cannot
write the case file, you have not understood the bug well enough to generalise from it yet.

Keep the case files even after the bug is fixed — they are the evidence for the rule, not a bug
list. But correct them when they become untrue — as R6 and R10 did when the build started
generating the test recordings — because a stale case file is worse than none: it is quotable.

When a rule earns its place, add the one-line summary to the table in
[AGENTS.md](../../AGENTS.md#read-this-first) as well — that table is what gets read; this file is
what gets read second.

- **A doc claim that restates a manifest field changes with that field.** Runtime floors, module format and entry points (`engines`, `exports`, `type` in `package.json`; toolchain versions in Gradle) are restated in READMEs and [Build.md](Build.md). When the diff touches one, grep the docs for the old value (for example `grep -rn 'Node.js 20' --include='*.md' .`) and update every hit in the same commit.

The same obligation runs through `doc/agents/`:

- **A new area gets a document, and a row in the map** in [AGENTS.md](../../AGENTS.md#where-things-are)
  and in [doc/README.md](../README.md). A document nothing links to is a document nobody opens.
- **Prefer a section link to a line number.** `AGENTS.md:364-372` pointed at nothing within a day of
  the file being reorganised; `Mcp.md#mcp-server-jfr-mcp` survives a move.
- **When you change a behaviour a document describes, change the document in the same commit.** Not
  the next one. The rule in `## Rules` about updating user docs applies to these too.
- **A design document records what was proposed at the time**, so leave `doc/plans/` as written and
  correct the record elsewhere. Do not retrofit a plan to match what shipped.

Checking the links costs nothing, so there is no excuse for a dead one you introduced:

```bash
scripts/check-doc-links.sh
```

A command a doc tells users to run through JBang is checked the same way: `scripts/check-jbang-refs.sh`
fails on an `<alias>@btraceio` or catalog file that btraceio/jbang-catalog does not have, and on a
`-D<property>` written after the alias (JBang passes it as a program argument, #353). It does not
run the command; R1 on the built jar still does that.

The link check runs in CI on every PR (`guardrails` job in `pr-tests.yml`) and also scans the top-level
`README.md`, `CLAUDE.md` and `CONTRIBUTING.md`, which the hand-run recipe never did — that is how
it caught `README.md` pointing at `parser/ARCHITECTURE.md`, a file that lives at
`parser-core/ARCHITECTURE.md`. The legacy misses that predated the gate are frozen as an allowlist
inside the script: an allowlisted miss is tolerated, a new miss fails, and an allowlist entry
whose link was fixed fails too until it is deleted — the list can only shrink. Three of the
allowed ones are the deliberate `filename.md` placeholders in
[doc/README.md](../README.md), four are footnote-style `[1]`–`[4]` references in
`doc/design/jfr2pprof.md` that are not links at all. The bar is that **your** change adds none,
which the script tells you in a second.

---

## Test fixtures

`./gradlew :jfr-shell:jdkMetadataTest` generates two complete JFR chunks with distinct custom event
types, asserts the later type is absent from the first chunk, and concatenates them. Its isolated
runtime has only the JDK recording backend (and asserts the Jafar plugin is absent), with separate
home/config/plugin directories. It drives the real TUI browser and Enter-key handler, then captures
LLM HTTP requests using a loopback stub, including subprocess runs of the shaded JFR shell and the
unified shell's thin JAR. It requires no downloaded recording or provider account. This is not a
terminal screenshot test or a live model-quality evaluation.
CI artifact collection must include custom Gradle Test tasks too: collecting only `test` and
`test8` drops this task's XML/HTML even though its failures stop the build. The PR workflow now
collects reports from all task directories under `build/test-results` and `build/reports/tests`.

The test recordings (`test-ap.jfr`, `test-jfr.jfr`, `test-dd.jfr`) are generated by the build — see
[test-recordings/README.md](../../test-recordings/README.md) — or copied from the checked-in
`tck-test.jfr`. The stripped fixtures in `dd-trace-java-stripped/` are deliberately broken and
several do not parse (`IllegalArgumentException: newPosition > limit`). To verify behaviour end to
end against a JVM's own output, record a real one:

```bash
java -XX:StartFlightRecording=duration=10s,filename=/tmp/spin.jfr,settings=profile Spin.java
```

`./get_resources.sh` downloads the real recordings from Dropbox where the network allows it; they then
take precedence over the generated ones.

> **Case file — the recording that was a web page.** On 2026-11-01 Dropbox answered every link in
> `get_resources.sh` with HTTP 200 and an HTML page titled "Dropbox - Link Temporarily Disabled".
> The script saved it as `test-dd.jfr` and exited 0. CI caches only `test-ap.jfr` and `test-jfr.jfr`,
> so `test-dd.jfr` was fetched fresh, and three `jfr-mcp` tests failed on assertions about MCP tool
> results; the cause, `Invalid JFR Magic Number: 3c21444f` (`<!DO`), was only in the test's stderr.
> The script now refuses any file without the `FLR\0` magic and says what it got instead.

> **Case file — deterministic here, deterministic there, different bytes.** `JfrGoldenDumpTest`
> `[2] TEST_AP` and `[3] TEST_JFR` failed in one development container on every run, with and
> without any change, with "fixture bytes changed", and passed on CI. The generator had fixed
> seeds and gave the same file on every run, so it was called deterministic; then, after different
> JDK builds were seen to write different files, deterministic per JDK build. It was neither. Same
> generator, same JDK 21 binary: `cbd7a797…` through Gradle, `2414a2d4…` with `java -cp`. The
> files had the same size and header and differed in one block, bytes 110,100 to 115,287, inside
> the constant-pool checkpoint, holding the same bytes in another order. `-XX:hashCode=<mode>`
> changed the hash for every mode, and the address-based modes gave a new file on each run: the
> JMC writer orders constant pools by iterating a `ConcurrentHashMap` keyed by type,
> `BuiltinType.hashCode` includes its `Types.Builtin` enum constant, and an enum's hash is its
> identity hash. The goldens no longer pin these bytes (#220), and the task passes
> `-XX:hashCode=2` (every identity hash is 1), with which Gradle, `java -cp` on JDK 21 and 25 and
> the CI runner all wrote `a61945b2…`. **"Same output twice" proves determinism only for the
> conditions both runs shared, and "differs between A and B" does not name the cause: vary one
> thing at a time (the launch, a flag such as `-XX:hashCode=1`) before pinning a hash of generated
> bytes or explaining why it moved.**

> **Case file — a stand-in recording found three bugs by being different.** The first generated
> `test-ap.jfr` had two chunks; the downloaded one had evidently always had one. Eight tests failed.
> Five abort tests (`ControlTest`, `CoreControlAbortTest`) got one event too many, because
> `Control.abort()` stops only the chunk whose handler called it while the others parse on.
> `TypedJafarParserTest.testConstantPoolIndexConsistency` assumed constant-pool ids are unique across
> the file; they are chunk-local. Two jfr-shell tests failed intermittently, and 200 repetitions
> showed why: `JafarConstantPoolSource` appends to an `ArrayList` from parallel chunk threads, so
> constant-pool queries on any multi-chunk file returned 180–207 of 208 entries in 34 runs, and once
> threw `ArrayIndexOutOfBoundsException`. Separately, the JMC writer's own `jdk.types.StackFrame` is
> pooled; the JVM writes frames inline, and jfr-mcp's frame extraction tests `instanceof Map`, so
> pooled frames produced empty flame graphs with no error. A synthetic fixture is a model of a
> producer: match its layout, not just its names, and when it fails a test, find out which of the two
> is wrong before changing either.

> **Case file — the fixtures have too few chunks to lose a race.** A consumer handed to
> `EventSource.streamEvents` (or a handler given to the parser) is called from one thread per chunk,
> concurrently. Every JfrPath operator kept its state in a plain `long[]`, `ArrayList` or `HashMap`
> anyway, and the suite was green, because the test recordings hold one or two chunks. On a
> generated 32-chunk recording with exactly 320,000 `bench.Sampled` events,
> `events/bench.Sampled | count()` returned 317233, 316995 and 316700 on three consecutive runs.
> `JfrPathConcurrentAggregationTest` now generates a 16-chunk recording of known contents and
> asserts exact results five times over; against the unfixed code 90 of its 105 runs failed: counts
> short by a few percent (`expected: <640000> but was: <613668>`), a
> `ConcurrentModificationException` out of `decorateByKey`, and
> `Index 34 out of bounds for length 33` out of a plain `events/<type>` listing. This is the
> `JafarConstantPoolSource` bug above, found a second time. When you write a consumer, treat it as
> concurrent with itself: read the event outside any lock, then update shared state through a
> `LongAdder`, a `ConcurrentHashMap` or a short `synchronized` block. When you test one, use a
> recording with many chunks and repeat the assertion; one green run on `test-jfr.jfr` says nothing.
> The order in which rows from different chunks arrive is still not defined.

> **Case file — download size matters too.** Before downloads became optional and atomic, a
> metadata E2E run exhausted disk space partway through a 1.7 GB `test-jfr.jfr`, after fetching
> the 170 MiB `test-ap.jfr`. Curl reported `Failure writing output to destination`. The current
> downloader uses a temporary file and removes failed downloads; generated fixtures avoid that
> cost when the test needs metadata shape rather than a particular workload.
