# Gates — what blocks a PR, and how to run each one

Every gate this repository enforces on a PR, in one table: what it checks, the
command that runs it locally, the command that regenerates its baseline, its
escape hatch, the CI job that runs it, and what it costs. This is the single
source of truth (R7): if a gate is not in this table, it does not exist — a
gate that lands adds its row here in the same change.

The harness these gates belong to was designed under four principles. The
evidence behind each is in
[the safety-harness plan](../plans/generated-code-safety-harness.md):

1. **Ratchet, not absolute.** Every new gate is green on current main and fails
   only on *new* violations. Absolute gates would demand a big-bang cleanup and
   get switched off; ratchets let a low-expertise operator merge safely with
   zero judgment calls.
2. **Escape hatches are reasoned and visible.** Breaking an API, raising an
   allocation or work budget, adding an ArchUnit violation each require a PR-body
   statement checked by a sibling of `scripts/parity-check.sh`. The harness
   cannot demand taste; it can demand a written reason at the exact moment the
   invariant bends.
3. **Deterministic oracles only, measured not reasoned.** Gates assert on
   bytes and names — allocation budgets in measured bytes, work budgets in
   counted calls, failure sets by test name, format checks against golden
   dumps — never on wall time,
   sleep-based race checks, or "did not throw".
4. **Layered cost.** PR-blocking gates run in minutes on synthetic fixtures;
   expensive nets (fuzzing sessions, JMH trends, real multi-GB recordings) run
   only in scheduled workflows.

Every command in the "Run locally" and "Regenerate baseline" columns has been
executed (R4); the wall-time column records what those runs measured.

## The table

| Gate | Checks | Run locally | Regenerate baseline | Escape hatch | CI job | Measured PR wall time |
|---|---|---|---|---|---|---|
| Doc links (R4) | Every relative link in the docs resolves; a new miss fails | `scripts/check-doc-links.sh` | none — the frozen allowlist inside the script shrinks as legacy misses are fixed; adding an entry requires fixing the document instead | none | `guardrails` | <1 s (0.8 s measured) |
| JBang catalog references (#353) | Every `<alias>@btraceio` and btraceio/jbang-catalog file link in the tracked user-facing docs, the installers, `release.yml`'s release notes and main sources (Java, `.jfrs` examples) exists in the live catalog, and no `-D<property>` follows an alias or installed command (JBang would pass it as a program argument); `doc/design`, `doc/plans` and `CHANGELOG.md` are records and not scanned. Exit 2 (not 1) when the catalog or root cannot be read | `scripts/check-jbang-refs.sh` (live catalog), or `--catalog <file>` | none — the catalog is the oracle; fix the doc, or add the alias to the catalog first | none | `guardrails` (last step, runs even if an earlier one failed) | ~1 s (0.74–1.19 s measured, incl. the catalog fetch) |
| Gate-script regression suite (R5) | The gates' own tests, including each gate's proof that it fires on bad input | `scripts/tests/run_all.sh` | none — the suite is the oracle; a gate with no fire test is not done | none | `guardrails` | 17 s local (22 test files, measured 2026-11-29) |
| MCP handshake identity (R1) | The fat jar `build` made is `jafar-mcp-*-all.jar` (none named `jfr-mcp-*-all.jar`), started with `--stdio` it writes only JSON-RPC to stdout, and it answers `initialize` with `serverInfo.name` `jafar-mcp` and a non-empty version | `./gradlew :jfr-mcp:shadowJar && scripts/mcp-handshake.sh` (set `JAVA` to a JDK 25+ launcher when `java` is older) | none | none | `tests` (JDK 21 cell, after the MCP smoke tests) | not measured locally (the change that added it had no Maven Central access); read it from the step's CI time |
| Relocation POM (`io.btrace:jfr-mcp`) | The POM published under the MCP server's former coordinates has `pom` packaging, no dependencies, and relocates to `io.btrace:jafar-mcp` at the build's own version; the server's POM is `jafar-mcp` and relocates nowhere | `./gradlew :jfr-mcp:verifyRelocationPom` | none | none | `tests` (JDK 21 cell, inside `./gradlew build`: `check` depends on it) | not measured locally, as above; it generates two POMs and parses them |
| Parity (Java/Go untyped parsers) | A production change to one untyped parser is stated for the other side in the PR body | `scripts/parity-check.sh --base origin/main` (local mode; CI reads the PR body) | none | `Parity: not applicable — <reason>` in the PR body | `parity` | <1 s local (measured); the CI job adds only two REST lookups (`scripts/pr-fetch.sh`, retried) |
| Typed parity (build-time/runtime generators) | A production change to one typed handler generator (`jafar-processor`, or `parser-codegen`'s `CodeGenerator`/`CodeGeneratorDeserializerFactory`/`FieldMapping`) is stated for the other in the PR body; `BuildTimeRuntimeParityTest` holds their values equal on the generated fixtures | `scripts/typed-parity-check.sh --base origin/main` (local mode; CI reads the PR body); `./gradlew :jafar-processor:test --tests '*BuildTimeRuntimeParityTest'` | none | `Typed-Parity: not applicable — <reason>` in the PR body | `typed-parity` (statement); `tests` (the value test, inside `:jafar-processor:test`) | <1 s local (measured); the CI job adds only two REST lookups (`scripts/pr-fetch.sh`, retried) |
| Formatting (Spotless) | Every Java file is formatted; runs on every Gradle build | `./gradlew spotlessCheck` | `./gradlew spotlessApply` rewrites the files — no baseline to regenerate | none | inside every Gradle invocation in `tests` | 9.5 s warm, local (measured) |
| Named failing set (R6) | Test failures are compared by name, never by count — a constant count can hide a swap | `scripts/failing-set.sh \| diff <before-dump> -` (dump before the change, diff after) | none — the standing set is dumped per run; compare dumps with `diff` | none | `aggregate-test-report` | the script is sub-second; the cost is the test suite's, not its own |
| API compatibility (japicmp per plane) | Every gated surface in `gradle/api-surfaces.txt` (parser, shell, mcp, hdump, pprof, otlp, llm-spi) is compared against the released bytes of its plane's baseline; incompatible changes beyond the accepted ratchet need a statement | `scripts/api-baseline.sh && ./gradlew apiCompat && scripts/api-break-check.sh --reports build/reports/api-compat --base origin/main` | shrink `gradle/api-accepted-breaks.txt`: entries are deleted when a baseline tag moves past the break; adding one is growth and needs the statement | `API-Break: <non-empty reason>` in the PR body | `api-compat` (comparison, every trigger) + `api-break` (statement, pull_request only) | 12.6 s warm with cached baselines, full chain (measured); ~26 s cold — 12.5 s baseline materialization + 13 s `apiCompat` (measured); CI numbers land with the PR that adds the jobs |
| Architecture boundaries (ArchUnit freeze) | The frozen rules in `arch-tests`: nothing outside the parser plane depends on parser internals, nothing outside `hdump-parser` depends on hdump internals, `api` packages never depend on their module's implementation packages, parser modules and `shell-core` never depend on consumer modules, parser implementation code declares no mutable static field, `api` packages never expose implementation types in public or protected signatures, nothing outside `pprof-parser`/`otlp-parser` depends on their internals, the six ServiceLoader SPI types remain interfaces, and SPI packages never depend on their implementations | `./gradlew :arch-tests:test` | `./gradlew :arch-tests:test -ParchFreeze` — only to shrink the committed violation store, or to record a deliberate grandfathering that shows up in the store diff | none — a new violation must be fixed | `tests` (JDK 21 cell, inside `./gradlew build`) | 45.5 s local, warm daemon (`./gradlew :arch-tests:test --rerun`, measured); 35–46 s across runs |
| Clean code (PMD) | Every Java module's main sources pass the curated ruleset `config/pmd/ruleset.xml`: no empty catch blocks, no empty control statements, no constructors calling overridable methods, no dead locals/fields/methods. A member that is invisible to the analysis on purpose (reflection-driven, updater-driven, a template-method ctor) suppresses at the member with `@SuppressWarnings("PMD.<Rule>")` and a comment saying why | `./gradlew pmdMain` | none — the ruleset ships green by policy; a rule that fires on the tree does not ship, and a finding is fixed or suppressed with its reason, never waved through | the in-code `@SuppressWarnings("PMD.<Rule>")` plus reason comment | `tests` (both matrix cells, inside every Gradle `check`) | 59 s all modules cold (measured); 14–28 s single module warm |
| Allocation budgets | Every public parse entry point (untyped JFR unfiltered and type-filtered, typed JFR, hdump, pprof, otlp) allocates, per fixed fixture, at most the bytes recorded in `gradle/allocation-budgets.properties` on its own JDK cell — chunk-pool decode threads included | `./gradlew :parser-core:allocationTest :parser-codegen:allocationTest :hdump-parser:test :pprof-parser:test :otlp-parser:test :parser-core:allocationTest8 :parser-codegen:allocationTest8` | edit `gradle/allocation-budgets.properties` (re-measure per the recipe in its comments); lowering a value is free, a raise needs the statement | `Alloc-Budget: <non-empty reason>` in the PR body | `tests` (both matrix cells) + `alloc-budget` (statement, pull_request only) | the four allocation tasks ~4 s each warm (measured; ~17 s combined); hdump/pprof/otlp add no task — their budget tests run inside the modules' existing `test` suites |
| Work budgets | Every untyped and typed JFR parse entry point (generic and generated untyped reader, unfiltered, type-filtered, `countEvents`, header start times, a start-time range that skips a chunk, `buildIndex`, a type filter with a recording index that skips a chunk; typed) does, per fixed fixture, exactly the work recorded in `gradle/work-budgets.properties`: chunks started and read, events read and decoded, varints read, values skipped, constant-pool entries indexed and decoded — counted by a test-only agent, not timed. Above fails; below fails "re-tighten" | `./gradlew :parser-core:workTest --rerun :parser-codegen:workTest --rerun :shell-core:workTest --rerun` | `./gradlew :parser-core:workTest :parser-codegen:workTest :shell-core:workTest -Pjafar.work.update --rerun` rewrites the lines in place; lowering a value is free, a raise needs the statement | `Work-Budget: <non-empty reason>` in the PR body | `tests` (JDK 21 cell, inside `./gradlew build`) + `work-budget` (statement, pull_request only) | 3.8 s warm for both tasks with `--rerun`, run in parallel (measured); `scripts/work-budget-check.sh` <1 s |
| Golden value dumps | Every corpus fixture — JFR: the committed two-chunk `tck-test.jfr` plus the two generated recordings; hdump, pprof, otlp: their deterministic builders' fixtures — is rendered to a sorted, value-complete canonical dump and compared against a committed digest plus per-type counts; the JFR digests cover events, constants and metadata | `./gradlew :parser-core:test --tests '*JfrGoldenDumpTest' --rerun`; `./gradlew :hdump-parser:cleanTest :pprof-parser:cleanTest :hdump-parser:test --tests '*Golden*' :pprof-parser:test --tests '*Golden*' --no-build-cache`; `./gradlew :otlp-parser:cleanTest :otlp-parser:test --tests '*Golden*' --no-build-cache` (the `cleanTest` + `--no-build-cache` pairs work around the same `--rerun` cache lie the allocation gate records) | `-Pjafar.golden.update --rerun` per fixture: `./gradlew :parser-core:test --tests '*JfrGoldenDumpTest' -Pjafar.golden.update --rerun`, `./gradlew :hdump-parser:test --tests '*HdumpGoldenDumpTest' -Pjafar.golden.update --rerun`, `./gradlew :pprof-parser:test --tests '*PprofGoldenDumpTest' -Pjafar.golden.update --rerun`, `./gradlew :otlp-parser:test --tests '*OtlpGoldenDumpTest' -Pjafar.golden.update --rerun` | none — an intended value change regenerates the golden and the diff *is* the review; a real recording that replaced a generated fixture is refused, never compared (the D1 skip below) | `tests` (JDK 21 cell, inside `./gradlew build`) | JFR suite 3.7–4.1 s warm (measured); hdump+pprof ~1.8 s combined, otlp ~1.8 s (measured) |
| Jazzer regression corpus | The committed inputs under `parser-core/src/test/resources/io/jafar/parser/fuzz/UntypedParserFuzzTestInputs/parseUntyped/` (the untyped parser) and `.../RecordingIndexFuzzTestInputs/readIndex/` and `.../readIndexBody/` (the recording index reader, as a whole file and with the CRC-32 trailer appended by the target) replay through their `@FuzzTest` targets inside ordinary `:parser-core:test`; the cause-chain oracle fails on any `Error` anywhere in the chain and on any root cause that is neither `io.jafar.*` nor `IOException`, and bounds each input's runtime (the hang oracle) | `./gradlew :parser-core:test --tests 'io.jafar.parser.fuzz.*' --rerun` | none — the corpus is the committed seeds; a new input is a hand-minimized crash file from a fuzz session, committed like any other change | the known-escapes allowlist below — a pinned escape, never a PR-body statement | `tests` (JDK 21 cell, inside `:parser-core:test`) | ~6 s warm (measured) |
| Adversarial recordings | The six `adv-*` seeds regenerate byte-identically from the committed enum — drift fails naming the seed and the regen command — and each seed's parse delivers one pinned specific outcome: a named exception class plus message fragment, or an exact delivered-event count ("did not crash" is not an outcome) | `./gradlew :test-recordings:generateAdversarialRecordings :test-recordings:test` | `./gradlew :test-recordings:generateAdversarialRecordings` | none — drift is fixed, or the case is deliberately rebuilt and re-pinned in the diff | `tests` (JDK 21 cell: drift in `:test-recordings:test`, pinned outcomes in `:parser-core:test`) | ~2 s warm (measured) |
| Known-escapes allowlist | An input listed in `parser-core/src/test/resources/io/jafar/parser/fuzz/known-escapes.txt` may escape the oracle only with exactly its pinned delivered throwable; an entry whose input no longer escapes FAILS "stale known-escape <sha>: remove the entry" — the list is shrink-only | `./gradlew :parser-core:test --tests 'io.jafar.parser.fuzz.*' --rerun` (the oracle enforces it; `EscapeOracleTest` proves each rule permanently) | none — no test or tool ever writes the list; growth is a visible hand edit in the diff, always with a `# reason:` line | the list itself — there is deliberately no third PR-body statement (I1, D3) | `tests` (JDK 21 cell, inside `:parser-core:test`) | included in the corpus row's ~6 s |
| Processor-count matrix (concurrency) | The three shell determinism nets, the pool-mirror abort tests, the JFR golden dumps, the shared-`ParsingContext` stress test, the typed type-filter race test and the recording index tests (both untyped readers) all hold at both pool extremes — `-XX:ActiveProcessorCount=1` and `=16`, i.e. `StreamingChunkParser` pool sizes 1 and 14 — and every covered class's JUnit XML carries the `availableProcessors=<n> …` audit line proving the flag reached that JVM (R9) | `./gradlew -Pjafar.activeProcessorCount=1 :shell-core:test --tests '*JFRSessionDeterminismTest' --rerun :jfr-shell:test --tests '*MultiChunkDeterminismTest' --tests '*ConstantPoolChunkLocalityTest' --rerun :parser-core:test --tests '*EventDecodeFailureTest' --tests '*JfrGoldenDumpTest' --tests '*RecordingIndexTest' --tests '*IndexSkippingTest' --rerun :parser-codegen:test --tests '*GeneratedEventDecodeFailureTest' --tests '*SharedParsingContextStressTest' --tests '*TypedTypeFilterChunkRaceTest' --tests '*GeneratedRecordingIndexTest' --tests '*GeneratedIndexSkippingTest' --tests '*GeneratedIndexDifferentialTest' --rerun` — then the same command with `=16` | none — the nets are the oracle | none — a race must be fixed | `concurrency-matrix` (both cells) | measured as separate invocations in the step-5 reports: nets 10 s at =1 / 6 s at =16; abort + goldens ~4 s / ~3 s; stress ~8 s / ~7.3 s warm; the single combined invocation lands with the first CI run (see the subsection's R8 note) |
| Java/Go differential oracle | The Java and the Go untyped parser dump every corpus fixture plus the shared `go-parser/jfr/testdata` node-pool recordings under the one canonical line format (`JfrCanonicalDump` on the Java side, `go-parser/internal/differential` on the Go side), and the dumps must be identical modulo the root-caused allowlist: headers validated first (fixture sha256, event count vs line count, one-sided errors), then event totals and per-type histograms exact, then a line merge whose first mismatch names the event type, the field path and both lines | `./gradlew :parser-core:differentialTest --rerun` (needs `go` on PATH — a missing `go` fails the test naming PATH and the exact attempted command, never skips) | none — the allowlist `parser-core/src/test/resources/differential/allowlist.txt` is hand-edited and shrink-only; fixing a divergence is forced to shrink it | none — each allowlist entry documents a root-caused divergence with its proof in its `# reason:` line; a new divergence is fixed or root-caused, never waved through | `differential` (runs when `parser-core/`, `parser-codegen/` or `go-parser/` changes, and on every non-PR trigger) | ~9 s warm locally over the 6 fixtures (measured); the task deliberately sits outside `check` because it needs the Go toolchain |
| Exploratory query checks (shells) | The queries `doc/cli/JFRPath.md` shows, typed into both shell jars (`java -jar ... script -`) on a committed recording, keep four rules: every example runs in both shells; jfr-shell and jafar-shell give the same `--format json` answer; a pipeline answers the same when its first operator runs on rows (`\| head(1000000000)` before it, or the base query held in a variable and piped); and misspelling a function, a named argument, a `--option` or a closed argument value (`agg`, `sortBy`, `asc`, `direction`) is an error | `./gradlew :jfr-shell:exploratoryTest`; `-PexploratoryJfrShellJar=… -PexploratoryJafarShellJar=… -PexploratoryBackendJar=…` runs it against other builds | none — the doc is the input, the recording is committed (`RecordingGenerator` rewrites it only when the doc names an event type it lacks) | none — `jfr-shell/src/exploratoryTest/resources/known-findings.txt` lists the known failures under one reason per defect; a listed check that passes fails "remove from known-findings.txt", so the list only shrinks | `tests` (JDK 21 cell, inside `./gradlew build`: `check` depends on it) | 28–41 s local at 1983 checks; 31 s at 2481 checks (the route checks in both shells) in twelve shell JVMs, four at a time (measured) |

## API evolution

**The surfaces and their baselines.** `gradle/api-surfaces.txt` is the single
list of gated API surfaces — one row per surface with its Gradle project,
release plane, baseline and the `pkg:`/`class:` entries that scope the
comparison. A surface's baseline is always *derived*, never hardcoded: from the
newest tag of its release plane, via
`scripts/derive-version.sh --plane <plane> --baseline-tag`. Published artifacts
(jafar-parser, jafar-shell, jafar-mcp) are downloaded straight from Maven Central
with `.sha1` verification; unpublished modules (hdump, pprof, otlp, the LLM SPI)
are built from a checkout of the baseline tag in a temp worktree. On a plane's
release tag, the old baseline is exactly the previous release. jafar-mcp was
published as jfr-mcp up to mcp/v0.30.0: its row is `maven:jafar-mcp,jfr-mcp`,
and a baseline from before the rename is fetched under the former artifactId,
with a line saying so.

**The stale-tag guard.** The derivation reads *local* tags, so a clone that
lacks a release tag derives an older baseline and reports changes that release
already shipped as breaks. This happened: a clone without `v0.30.0` compared
against v0.29.0 and reported three `PprofProfile$Sample` breaks that CI (full
tag fetch) did not. `scripts/api-baseline.sh` therefore first lists the release
tags (`vX.Y.Z`, `<plane>/vX.Y.Z`) of `${JAFAR_API_BASELINE_REMOTE:-origin}` with
`git ls-remote` and exits 1, naming the missing tags and
`git fetch --tags origin`, if any are absent locally. An unreachable remote
only warns.

**The released-bytes guard.** The comparison is against the *released* bytes,
never against something Gradle resolved. `settings.gradle` substitutes
`io.btrace:jafar-parser` with the composite build, so a baseline resolved
through Gradle would quietly compare current code with itself (R9). Every
`apiCompat*` task therefore logs the baseline's provenance — Maven coordinates
or `tag@commit`, with the sha256 of both sides — and fails on a substituted or
stale baseline jar whose bytes do not match its `BASELINE` stamp.

**The `ignoreMissingClasses` limit (R8).** The japicmp tasks run with
`ignoreMissingClasses=true`, so a breaking change to a *supertype* that lives in
a dependency outside the gated packages is not seen by this gate.

**Statement policy.** While every plane is 0.x, *every* incompatible change
needs an `API-Break: <reason>` statement in the PR body — RELEASING.md's "no
compatibility guarantees yet" does not create an exemption. The major-tag
exemption (a breaking change ships on a new major plane tag) applies only from
1.0 and is not automated: the gate runs on PRs, which cannot see tagging
decisions, so the exemption stays a documented reason inside the statement
rather than a code path.

## Architecture boundaries (ArchUnit freeze)

**The rules.** The `arch-tests` module
(`arch-tests/src/test/java/io/jafar/arch/`) runs nine frozen ArchUnit rules
and one unfrozen one, in plain words:

- **(a)** only the parser plane (`parser-core`, `parser-codegen`) may depend
  on `io.jafar.parser.impl..` or `io.jafar.parser.internal_api..`;
- **(b)** only `hdump-parser` may depend on `io.jafar.hdump.impl..`,
  `io.jafar.hdump.internal..` or `io.jafar.hdump.index..`;
- **(c)** within `parser-core`, `hdump-parser`, `pprof-parser` and
  `otlp-parser`, classes in an `..api..` package never depend on that module's
  `impl`/`internal`/`internal_api`/`index` packages (`parser-codegen` is
  deliberately absent from this rule — generating classes *into*
  `io.jafar.parser.impl` is its purpose);
- **(d)** the parser modules and `shell-core` never depend on the consumer
  modules (shells, plugins, MCP, processors, tools) — the dependency direction
  is shells → shell-core → parser, never the reverse;
- **(e)** classes in the parser modules' non-api packages declare no field
  that is `static` and not `final` (synthetic fields are ignored);
- **(f)** within `parser-core`, `hdump-parser`, `pprof-parser` and
  `otlp-parser`, classes in an `..api..` package never expose that module's
  implementation types in public or protected *signatures* — parameters,
  returns, throws, fields, supertypes, generic arguments included. Rule (c)
  governs dependencies; this sharpens the api-facing half: an api factory may
  construct an impl class behind the api type (`HeapDumpParser.parse` builds a
  `HeapDumpImpl` behind `HeapDump`), but a signature may not leak one;
- **(g)** only `pprof-parser` may depend on `io.jafar.pprof.internal..`, and
  only `otlp-parser` on `io.jafar.otlp.internal..` — the pprof/otlp analogue
  of rule (b);
- **(h)** the ServiceLoader SPI types (`JfrBackend`, `ShellModule`,
  `LlmBackend`, `HandlerFactory`, `DeserializerFactory`,
  `UntypedEventStreamFactory`) remain interfaces — converting any of them
  breaks every external implementation at once;
- **(i)** the ServiceLoader SPIs never know their implementations: classes in
  `io.jafar.shell.backend..` outside `..backend.impl..` never depend on
  `io.jafar.shell.backend.impl..`, and classes in
  `io.jafar.shell.core.llm..` never depend on `io.jafar.shell.llm..` —
  backends are discovered, never hard-wired;
- **(j)** no class formats or case-maps with the JVM default locale.
  Forbidden, whether called, used as a method reference or reached through a
  subtype of the owner: `String.format(String, ...)`, `String.formatted(...)`,
  `String.toLowerCase()`, `String.toUpperCase()`,
  `PrintStream`/`PrintWriter`/`Console` `printf`/`format(String, ...)`,
  `MessageFormat.format(String, ...)` and `new MessageFormat(String)`, the
  no-argument `NumberFormat` factories (`getInstance`, `getNumberInstance`,
  `getPercentInstance`, `getIntegerInstance`, `getCurrencyInstance`,
  `getCompactNumberInstance`), `new DecimalFormat()`/`(String)`, any
  `java.util.Formatter` constructor without a `Locale`,
  `DateTimeFormatter.ofPattern(String)` and `ofLocalized*`,
  `DateTimeFormatterBuilder.toFormatter()`, `new SimpleDateFormat()`/`(String)`,
  the `DateFormat` factories without a `Locale`, `DecimalFormatSymbols` and
  `DateFormatSymbols` without a `Locale`, and `Console`
  `readLine`/`readPassword(String, ...)` (the list is
  `ArchitectureRules.DEFAULT_LOCALE_MEMBERS`; the fire test requires every
  entry to be reported from a fixture). Pass a `Locale` —
  `Locale.ROOT` for anything a program, an agent or a bug report reads. On a
  ru-RU or de-DE host those calls wrote `"47,8%"` next to the JSON number
  `47.8` (issue #224); under ar-EG `%d` wrote Arabic-Indic digits; under
  tr-TR `"I".toLowerCase()` is a dotless `"ı"`, so `jfr_list_types` with
  `filter=initial` found no types and `gcroots/jni_global | count` gave 0
  (issue #264). Rule (j) is **not frozen**: there is no grandfathered
  debt, so its test checks the rule directly and any new call fails the build.
  It covers the classified modules' main classes like the other rules; the
  `parser-core` multi-release overlays (`src/java9|13|21`), `test-*` modules
  and the separate `demo/` build are outside it, so a change there is checked
  by hand (all of them were clean when the rule was added, except `demo/`; for
  case mapping, `test-recordings` had one call, fixed with #264).

**Membership comes from class dirs.** Every covered module's *compiled*
classes are imported from `<module>/build/classes/java/main`, and module
membership — defined once, in `arch-tests/build.gradle` — is what the rules
test, not package names: packages overlap across modules
(`io.jafar.parser.impl` exists in both parser-core and parser-codegen), so a
package-name rule would be ambiguous. `ModuleCoverageTest` keeps the import
non-vacuous: every covered module must import more than zero classes — the
Java-25 shell modules and the Java-8 parser modules alike — and every module
in `settings.gradle` must be either classified in a group or exempt. The
exemption convention: modules named `test-*` are test tooling
(`test-recordings`, and any later test-support module), `parser` is the
aggregate re-export with no sources of its own, and `arch-tests` covers itself.
An unclassified module fails with `classify <m> in arch-tests/build.gradle`.

**The freeze store.** Violations that exist today are grandfathered in a
committed text store, `arch-tests/src/test/resources/archunit_store/`.
No ordinary run can add to it: store creation and refreeze are off unless
`-ParchFreeze` is passed, so a new violation fails the build and must be
fixed. There is deliberately no PR-body statement for one (Q14): a deliberate
grandfathering is a hand edit to the store, visible in the diff.
`ArchRuleFireTest` proves each rule fires on a synthetic violator, naming the
rule, and proves in CI mode that the store is byte-identical after both a
failing and a passing check.

**R8 — what this gate does not see.**

- `demo/` is a separate Gradle build; its reach-in is not covered.
- parser-core's multi-release overlay class dirs (`java9`, `java13`, `java21`)
  are not imported: they override classes already counted from the main class
  dir, and importing both would register the same class names twice.
- `jafar-processor`'s two reach-ins live in code-generation templates shipped
  as resources (`templates/FactoryTemplate.java`, `HandlerTemplate.java`),
  which are never compiled, so no bytecode-level rule sees them.
- The store also freezes transitive bytecode dependencies (generic type
  arguments flowing through public signatures) that source-text reach-in
counts do not include; all are frozen, so the ratchet still holds.

## Clean code (PMD)

**What it checks.** Every Java module's *main* sources are analyzed by PMD with the curated
ruleset `config/pmd/ruleset.xml`, wired into `check` (so `./gradlew build` runs it) as a manual
`pmdMain` task per module: no empty catch blocks, no empty control statements, no constructors
calling overridable methods, no dead locals/fields/methods. A member that is deliberately
invisible to that analysis — invoked reflectively by tests, written through an
`AtomicReferenceFieldUpdater` by field name, or a template-method constructor dispatching to
an overridable hook — suppresses at the member with `@SuppressWarnings("PMD.<Rule>")` and a
comment saying why; the two living examples are `JafarMcpServer` (test-reflective legacy
handlers) and `MetadataClass.typeSkipper` (updater-driven).

**Ships green by policy.** A rule that fires on the current tree does not ship; a finding is
fixed or suppressed with its reason, never waved through. When deleting dead code, keep the
side effects: an "unused" local in a parser is often a stream-advancing read — drop the
variable, keep the call.

**Why not the Gradle `pmd` plugin.** The plugin registers a `pmd<SourceSet>` task for every
source set and wires them into `check`, and those tasks depend on their source set's compile
tasks. parser-core's MR-JAR source sets (`java9`/`java13`/`java21`) have auto-created compile
tasks with no `--release` option that nothing in the tree executes (they fail on a JDK 8
toolchain); the plugin would drag them into every build. One manual task per module, main
sources only, keeps the graph exactly as it was.

**R8 — what this gate does not see.**

- Test sources: local shortcuts are allowed there, and keeping the gate on main sources
  keeps the graph clean (above).
- Reflection and updater patterns: invisible to static analysis; the suppression comment
  is the honest record that a human confirmed the use.

## Allocation budgets

**What is budgeted.** `gradle/allocation-budgets.properties` records, per
public parse entry point, fixture and JDK major, the bytes one parse may
allocate: the untyped JFR parse (`parser-core.untyped.tck-test.jfr`, on the
committed `tck-test.jfr`), the same parse with a type filter
(`parser-core.untyped-filtered.tck-test.jfr` with the generic reader,
`parser-codegen.untyped-filtered.tck-test.jfr` with the generated one: 1,892
`jdk.GCHeapSummary` events decoded, the other 65,765 skipped, so an
allocation per skipped event fails both), the typed JFR parse
(`parser-codegen.typed.tck-test.jfr`), and the hdump, pprof and otlp parse
entry points on their deterministic builders' minimal fixtures. The JFR
cells run in dedicated Gradle tasks — `allocationTest` (JDK 21) and
`allocationTest8` (JDK 8) — outside the ordinary test suites; the latter
three parse single-threaded (verified: no `Executor`/`new Thread`/parallel
stream on their parse path; every run logs `poolThreads=0`), so they run in
the normal `test` task with a calling-thread meter and carry explicit
`jdk8=excluded: …` lines instead of a JDK 8 budget.

**Header counting.** `parser-core.untyped-headers.tck-test.jfr` and
`parser-codegen.untyped-headers.tck-test.jfr` budget the untyped parse of
`tck-test.jfr` with one header handler for every type and no value handler
(`handleHeaders`), with the generic and the generated reader: 67,657 headers
read, no event decoded, about 1.79 MB against the unfiltered key's 44.2 MB.
An allocation per header fails both (`HeaderCountAllocationBudgetTest` and
its three twins; measurements and the mutation in the budget file). The same
tests measure the generated `test-ap.jfr`
(`*.untyped-headers.test-ap.jfr`), where every header skips two fields before
its start time, so an allocation in the skipping fails there.

**The meter.** `AllocationMeter` (`test-support`) sums the calling thread's
allocation delta plus the *absolute* counters of every chunk-pool thread,
read on that thread from the `onChunkEnd` parser-listener callback while the
thread is still alive — pool threads die at parse end and report -1
afterwards. The JFR cells assert pool-thread freshness (no thread id repeats
between warm-up and measured parses): a reused thread's absolute counter
would double-count. Every run prints an `alloc <key> measured=… budget=…
tol=… vm=…` line (R3: where the value came from), and the JFR tests an
`aggregate=… callingThreadOnly=… pool=…` audit line — the split that shows
the pool threads, not the caller, carry the decode (46.3 MB of 46.4 MB on
jdk21), which is what makes a calling-thread-only meter blind to the
regressions this gate exists to catch.

**The pins.** The allocation tasks run with `-XX:ActiveProcessorCount=4`,
which pins `StreamingChunkParser`'s per-parse pool at `max(4-2,1) = 2`
threads — exactly the two chunks of `tck-test.jfr` — and with
`-XX:TieredStopAtLevel=1` (C1): under default tiered compilation, whether
C2's escape analysis has eliminated allocations in the hot decode loop by
the measured parse depends on compile-queue timing, wobbling the same
measurement by 0.6–6% between runs; under C1 it is byte-identical. The
JDK 8 untyped task also runs with `-Xms2g -Xmn1g`, so that no garbage
collection happens during the test.

> **Case file — the counter that a collection moves.** `allocationTest8`
> failed on 3 of 25 PR runs in November 2026, on unrelated changes, always
> on the same JVM (Temurin 8u512): 45,255,192, 45,255,224 and 45,440,912
> bytes against a budget of 44,594,232, while a run 17 minutes after one of
> them measured 44,594,688. The extra bytes were all on the pool threads;
> the calling thread's share was identical. Locally the test was
> byte-exact in 15 runs, and in 10 more with six busy loops on 4 cores, so
> it was not thread timing. Forcing collections reproduced it: with
> `-Xmn16m` (23 collections) the pool sum was 45.32–45.48 MB in six runs;
> with `-Xms2g -Xmn1g` (0 collections) it was 44,510,280, the budgeted
> figure. JDK 21 stayed byte-exact through 10 collections, and
> `parser-core` uses no soft or weak references, so the extra is in JDK 8's per-thread
> allocated-bytes counter, not in what the parser allocates. With only
> `-Xmx2g` the JVM starts small and collects about twice during the test;
> on CI one of those collections sometimes fell inside the measured parse.
> **An allocation gate is only byte-exact if nothing else that moves its
> counter can happen during the measurement — on JDK 8 that includes a
> collection.** The typed JDK 8 task was not examined for the same effect;
> its 310,000-byte tolerance may be hiding it (R8).

**Determinism, spread, tolerances.** Two warm-up parses are discarded (the
first pays ~14× the steady state in lazy init). The pool-thread share
measured byte-identical across consecutive runs and across all four locally
installed JDK 21 builds (Temurin, Zulu, Liberica, Graal — the measurement
tables and per-build comments are in the budget file). Each key's tolerance
is recorded there with its rationale: 2048 (untyped jdk21/jdk8, hdump, otlp),
4096 (pprof), 310,000 (typed — covering an occasional one-off lazy-init
outlier on a pool thread under Zulu, root cause not hunted, R8). A measured
value more than the tolerance *below* the budget fails with "re-tighten:
set <key>=<n>", so a loosened budget cannot linger.

**Raising a budget.** `scripts/alloc-budget-check.sh --base origin/main`
compares the budget file against the base ref: raising a value, raising a
tolerance, or turning a budgeted key into `excluded: …` requires
`Alloc-Budget: <non-empty reason>` in the PR body. Lowering a value, adding
a key, or leaving the file unchanged passes; deleting the file is refused
(it would un-gate every key). Re-measuring a key: the recipe — toolchain
forcing, `cleanTest` + `--no-build-cache`, per-task `--rerun`, auditing the
`vm=` line — is recorded in the budget file's comments. Gradle's build cache
restores another JVM's test result because the test JVM is not in the cache
key, so a green cached or `UP-TO-DATE` run is not evidence of a
measurement. (The `vm=` line of the audit output names the JVM that actually
ran — trust it, not the exit status.)

**R8 — what is not verified.** The jdk8 keys were measured on Zulu 8.0.482,
not Temurin: sdkman no longer offers a Temurin 8 build. Every CI job that runs
Gradle installs its JDKs with `.github/actions/liberica-jdks`: Liberica 8, 25
and 21 (the newest updates; the pinned golden and snapshot-publish cells take
21.0.13), with Gradle given exactly those (`installations.fromEnv`, no
auto-detection, no auto-download — a missing JDK fails the build). So the
measured build and the CI build differ in vendor and patch level. The tolerances carry headroom for exactly this (2048 where
the measured build-to-build spread is 16–64 bytes); if a CI cell reds on a
budget key, the first move is to re-measure on the CI image and adjust the
value — with an `Alloc-Budget:` statement if the change is a raise.

## Work budgets

**What is budgeted.** `gradle/work-budgets.properties` records, per parse entry point and fixture,
the exact counts of eight kinds of work one parse does — `chunks.started`, `chunks.read`,
`events.read`, `events.decoded`, `varints.read`, `values.skipped`, `constants.indexed`,
`constants.decoded` — for these cells: the generic untyped reader unfiltered, type-filtered
(`jdk.GCHeapSummary`), `countEvents()`, header handlers with start times on `test-ap.jfr`, a
start-time range that skips the first of `tck-test.jfr`'s two chunks, `buildIndex()` (the
recording index's header pass), and the type-filtered parse with that index (`withIndex`), which
skips the second chunk from its header; and, in `shell-core`'s own `workTest`, two JfrPath queries
over a recording with a valid stored index (`count()`, which must start no chunk, and a filtered
count, which skips one); the generated untyped reader
unfiltered and type-filtered; and the typed parse. It is the time-free counterpart of the allocation
gate: it catches algorithmic regressions — a filter decoding what it drops, a range that stops
skipping chunks, a header count that reads payloads — that leave every result the same. The design,
the method behind each counter and the evidence are in
[work-budgets.md](../plans/work-budgets.md).

**How it counts.** A test-only `java.lang.instrument` agent (`test-support/src/agent`, jar
`test-support/build/work-agent/jafar-work-agent-*.jar`, ASM bundled) inserts a counter call at
method entries and call sites listed once in `io.jafar.testsupport.work.WorkProbes`. No parser main
source changes, so neither parity gate applies. Classes parser-codegen generates at runtime are not
instrumented; their work counts at the stable call that runs them. A probe the agent cannot place
fails the run (`jafar.work.errors`), and `WorkProbesTest` in `:test-support:test` requires every
probe to be placed exactly once in the compiled parser classes — a renamed method fails loudly, it
never leaves a counter at 0 (R3).

**No tolerance, no pins.** Counts are exact. The `workTest` tasks pin neither the processor count
nor the JIT: the counts were identical over 5 runs, at `-Pjafar.activeProcessorCount=1` and `=16`
(the matrix flag reaches `workTest`), and on JDK 25 as on JDK 21; each cell also parses three times
in-JVM and fails if the three counts differ. So there is one cell per entry point, in the JDK 21
`build`, and no JDK 8 task. Every run prints `work <entry> runs=[…] … availableProcessors=<n>
vm=<vendor> <version>` and `work <key> measured=<n> budget=<b>` per counter (R3, R9).

**Raising a budget.** `scripts/work-budget-check.sh --base origin/main` compares the file against
the base ref: raising a value, or adding a nonzero key to an entry point that has keys at base,
requires `Work-Budget: <non-empty reason>` in the PR body. Lowering a value, adding a new entry
point, adding a zero key or leaving the file unchanged passes; deleting the file is refused.

**R8 — what it cannot catch.** Constant-factor regressions change no counter (the varint inlining
of #250 is the example), nor does work confined to generated classes that never reaches a probe, or
a decode path added outside the probed methods. See section 8 of the design doc.

## Format correctness: golden dumps, the fuzz corpus, adversarial recordings

The step-4 nets pin *parsed values*, not just "did not throw" (R9): a
golden dump per fixture, a fuzz corpus with a cause-chain oracle, and
deterministically generated adversarial recordings. All three run inside
the ordinary `tests` job — no new CI time beyond the suites themselves.

### Golden value dumps

**What is rendered.** For JFR, `JfrCanonicalDump` (`test-support`) is the
one canonical line format: every event as `<type> k=v …` built from
`Values.resolvedDeep`, sorted dotted keys, arrays as `.0 .1 …`,
`byte[]` and string-constant wrappers as `b<len>:<hex>`, `\n`/`\r`
escaped, floats and doubles as `f:%016x` IEEE-754 bit patterns, no chunk
identity. hdump, pprof and otlp render their public `api` models into
sorted `<kind> k=v…` lines (classes/fields/instances/roots/strings;
samples with resolved locations, functions, strings, mappings, value
types; profiles, samples, locations, functions, the string table,
attributes).

**How a golden is stored.** One text file per fixture at
`<module>/src/test/golden/<fixture>.golden`: `fixture=`,
`fixture-sha256=`, `lines=`, `digest=` and sorted `count.<type>=` lines.
The digest is the sha256 over the sorted per-line sha256 values, so the
repo never stores a full dump and the comparison never holds one in
memory either. A changed dump line, a changed count or a changed line
total each fail, naming the fixture, the first differing golden line,
both digests and the regeneration command.

**Regeneration.** An intended value change regenerates the golden with
`-Pjafar.golden.update --rerun` (per-fixture commands in the table) and
the resulting golden diff is the review. The commands are the ones the
failure messages print, and were executed to produce the committed
goldens (R4).

**The D1 skip — real recordings are refused.** `./get_resources.sh` can
replace a generated recording with a real download (it deletes the
`.generated` marker). A golden test on an unmarked fixture is *aborted
(SKIPPED)* — never compared, never failed, never passed — with:

> `<path> is a real recording (no .generated marker): golden compare
> refused. Fix: delete it, then ./gradlew :test-recordings:generateTestRecordings`

so a fixture swap cannot silently change what the gate checks. The
committed `tck-test.jfr` is a real recording by design; its golden tests
do not run the guard on it.

**The fixture-sha rule.** The golden pins the fixture bytes' sha256
(pprof and otlp builders produce deterministic bytes, so theirs is
pinned; the hdump case and the two generated JFR fixtures are the
exceptions below). A differing sha fails
with "fixture bytes changed (generator/builder output), not a parser
value change — regenerate: <cmd>": a builder change can never masquerade
as a parser value change, and a parser change can never be waved away
as a builder change. The committed `tck-test.jfr` keeps its pin.

**Where the full dump goes.** On a digest mismatch the full sorted dump
is written to `<module>/build/golden-actual/<fixture>.dump`, with the
new golden beside it — for `tck-test.jfr` that is about 454 MB
(453,889,122 bytes, measured), which is why goldens are stored as
digests. A green run never materializes the dump.

**Determinism and cost.** Three consecutive runs produced identical
digests per fixture (measured). The JFR suite costs ~4 s warm, the
hdump+pprof and otlp suites ~2 s each (measured); the tck digest itself
computes in ~2 s at `-Xmx1g`.

### The Jazzer regression corpus

The `@FuzzTest` targets `UntypedParserFuzzTest#parseUntyped`,
`RecordingIndexFuzzTest#readIndex` (the reader of the recording index, which
parses files anyone with write access to an index location can make up; its
seeds are indexes of two corpus recordings and damaged copies of them, and an
input it accepts must write back to the same bytes) and
`RecordingIndexFuzzTest#readIndexBody` (the same, with the target appending
the CRC-32 trailer: a whole-file mutation almost always fails the checksum,
the reader's first check, so `readIndex` alone stays at the seeds' coverage —
213 edges after 759,106 executions — while `readIndexBody` reaches the
decoder) live in
parser-core's JDK-21 `test` source set (Jazzer `jazzer-junit` 0.30.0,
Apache-2.0). In regression mode — ordinary
`./gradlew :parser-core:test --tests 'io.jafar.parser.fuzz.*' --rerun`,
no `JAZZER_FUZZ=1` and no separate driver — Jazzer replays every file committed
under
`parser-core/src/test/resources/io/jafar/parser/fuzz/UntypedParserFuzzTestInputs/parseUntyped/`
(plus a built-in `<empty input>` case). The committed seeds are the
adversarial recordings below; a new input is a hand-minimized crash file
from a fuzz session, committed like any other change.

**The cause-chain oracle (D4).** The verdict walks the *whole* cause
chain, not just the delivered throwable: any `Error` anywhere in the
chain fails, and the root cause must be an `io.jafar.*` exception or an
`IOException`. Every failure message names the input's sha256 and the
chain (`A <- B <- C`). `EscapeOracleTest` proves each rule permanently,
including the injected-IAE, SOE-in-chain, OOM, hang and stale-escape
fires.

**The hang bound.** Each input's parse runs on a single-thread executor
and is bounded by `jafar.fuzz.inputTimeoutMs` (default 10000 ms); a
timeout fails "hang" naming the input sha. A hang has no throwable, so
it can never be pinned in the known-escapes list.

**Quiet logs.** The parser's slf4j logging is quieted in the test JVM
(`org.slf4j.simpleLogger.log.io.jafar=error`) and the oracle silences
stderr around the parse (see R8 below for why, and for what that hides).

### Known escapes (I1)

`parser-core/src/test/resources/io/jafar/parser/fuzz/known-escapes.txt`
is a **shrink-only** allowlist, enforced the way the ArchUnit freeze
store is: no test or tool ever writes it, and growth is possible only
by a visible hand edit in the diff — always an entry line
(`<sha256-of-input> <delivered-throwable-FQCN>`) preceded by a
`# reason:` line. The "delivered" throwable is the outermost of the
chain the oracle saw.

- a listed input passes **only** when it escapes with exactly that
  delivered throwable — anything else fails;
- a listed input that no longer escapes at all fails "stale known-escape
  <sha>: remove the entry", so fixing a parser defect is forced to shrink
  the list;
- a hang can never be listed;
- an entry only ever corresponds to an input committed in the corpus dir
  (the outcome tests enforce that).

There is deliberately no third PR-body statement (D3): a crash or
escape found by fuzzing or the adversarial recordings is either fixed in
the parser — as a parser change like any other, with its Java/Go parity
outcome — or pinned here with its reason.

**The list is empty today, and a pin does not make a fuzz session
green.** A pin excuses one input by sha256; a coverage-guided session
mutates that input into thousands of neighbours with other hashes that
trip the same defect. While the list held the adversarial cases
`deep-metadata`, `huge-length` and `string-table-size`, every nightly
session re-found one of those defects (or the unchecked chunk header
next to them) within seconds. Pin an escape to keep the *regression
replay* green while a fix is pending; expect the *nightly* to stay red
until the defect itself is gone.

### Adversarial recordings

`test-recordings` generates six deterministic adversarial recordings
(`adv-*` seeds) into the fuzz corpus dir, so they replay in every
`:parser-core:test` run and their outcomes are additionally pinned by
`AdversarialOutcomeTest`. See
[test-recordings/README.md](../../test-recordings/README.md) for the
case table and the file-naming rule.

**R8 — what this step covers, and what it does not.**

- Constants and metadata *are* covered for JFR: the digests include
  golden-only `C ` (constant-pool) and `M ` (metadata) lines keyed by
  chunk ordinal — 10,089 such lines in the `tck-test.jfr` golden. The
  pools are readable at `onChunkEnd`, so nothing was left out.
- The hdump golden pins a **null** fixture sha: the HPROF generator
  writes `System.currentTimeMillis()` into the header, so the file's
  bytes differ on every build. The timestamp is excluded from the dump
  and commented in the test, but the fixture-sha rule cannot guard that
  golden against builder changes.
- The two generated JFR fixtures (`test-ap.jfr`, `test-jfr.jfr`) also pin
  a null fixture sha. Their bytes follow the identity hashes of the JVM
  that ran the generator: the JMC writer orders constant pools by a hash
  map whose keys hash an enum constant. Without a fixed identity hash the
  same input gave different bytes (same digest, different layout) on
  Temurin 21.0.3/21.0.4/21.0.5 and Liberica 21.0.2, and on one Ubuntu
  JDK 21.0.12 through Gradle versus `java -cp`; hashes and method are in
  [test-recordings/README.md](../../test-recordings/README.md).
  `:test-recordings:generateTestRecordings` now runs the generator with
  `-XX:hashCode=2`, which gave identical bytes on every JVM it was tried
  on (JDK 21 and 25, HotSpot). The pin stays off: the builds listed above
  have not been tried with the flag, and a JMC writer upgrade reorders the
  pools anyway. The digest, which does not depend on the JVM, is the gate;
  the fixture-sha rule survives only for the committed `tck-test.jfr`.
- `parser-core/src/test/resources/test-dd.jfr` is deliberately not in
  the corpus: it is a byte-for-byte copy of `test-jfr.jfr`, so a golden
  for it would be a permanently identical second file with no added
  coverage.
- The `huge-length` seed declares a string length of `1 << 24`, not the
  exact `2^31` an earlier build used. The 2^31 declared length narrows
  to a negative `int` and drives an uninterruptible per-unit loop that
  survives `shutdownNow()` — an abandoned executor burned ~17 CPU-hours
  on it before the seed was shrunk. The 2^31 variant is the real
  unbounded-work vector: recorded here, not fixed (D3).
- The oracle silences stderr around the parse: the deep-metadata case
  makes the parser log an exception per recursion level, and one green
  replay before that fix wrote a **506 MB JUnit XML** (4.8M stack-frame
  lines in system-err; 14.7 KB after). The verdict carries the chain;
  parse logs are noise. The side effect is accepted: parser WARN/ERROR
  logging on a fuzz input is invisible in the XML.
- The pprof and otlp renderers cover `mapping` lines, but none of the
  committed fixtures contains a mapping — that decode path is not
  pinned by a golden today.

## Differential oracles: Java vs Go untyped dumps

The golden dumps pin one parser's values against a committed digest; the
differential pins two parsers against each other. The Java untyped parser
and the Go untyped parser each render the same fixtures into the **one
canonical line format** and the two dumps must be identical modulo the
root-caused allowlist.

**The one format (R7).** Every event is one line `<type> k=v …` built from
`Values.resolvedDeep` (Java) / `jfr.ResolveDeepMap` (Go) — deep
constant-pool resolution, never the collapsed variant — with sorted dotted
keys, arrays as `.0 .1 …`, `byte[]` and string-constant wrappers as
`b<len>:<hex>`, `\n` and `\r` escaped, floats and doubles as `f:%016x`
IEEE-754 bit patterns (bit equality, not decimal — the two parsers' float
formatting never agrees, their bits do), `null` printed as `null`, and no
chunk identity anywhere. Each dump starts with
`# jafar-dump v1 side=<java|go> fixture-sha256=<hex> events=<n>`; a refused
recording yields a header `… error=<msg>` and nothing else, so an empty or
stale dump can never pass as agreement.

**What runs.** `:parser-core:differentialTest` — deliberately outside
`check` and excluded from the ordinary `test` task, because it needs the Go
toolchain — runs `JavaGoDifferentialTest` over the JFR corpus
(`tck-test.jfr` plus the two generated recordings) and the shared
`go-parser/jfr/testdata` node-pool fixtures. The Java side dumps in-JVM
through `JfrCanonicalDump`; the Go side is
`go run ./internal/differential/cmd/jfrdump` inside `go-parser`, its stderr
relayed into the test log. A missing `go` on PATH fails the test naming
PATH and the exact attempted command (R3) — it never skips.

**The compare.** `DumpComparator` validates the headers first (kb/probe-pitfalls
1–2: a stale or empty dump, a swapped side, a header/body count disagreement
or a one-sided `error=` each fails with its cause before any line is
compared — never "all lines differ"), then requires the event totals and
per-type histograms to match exactly (`tck-test.jfr`: 67,657 events on both
sides, identical histograms), then line-merges the two sorted dumps; the
first mismatch fails naming the event type, the field path (with both value
renderings) and both full lines.

**The allowlist.**
`parser-core/src/test/resources/differential/allowlist.txt` is a
shrink-only, hand-edited list, enforced the way the fuzz known-escapes list
and the ArchUnit freeze store are: no test or tool writes it, and growth is
a visible hand edit in the diff. Two entry kinds: `equiv <type> <fieldPath>
<rule>` normalizes both sides' rendering *before* comparing — the values
themselves stay compared, so an equiv can never hide a value divergence —
and documents a representational difference; `diverge <type> <fieldPath>
side=<java|go>` excludes the field on both sides and names the side at fault
— a real cross-parser divergence. Every entry carries its proof in its
`# reason:` line. A stale entry fails — an equiv whose rule normalized
nothing on any fixture carrying its type, a diverge whose field no longer
differs — so fixing a divergence is forced to shrink the list. The list is
corpus-level while the compare runs fixture by fixture, so an entry whose
event type appears in no corpus fixture is silent: a typo'd type name is a
review catch, not a gate catch.

**The endpoint outcome (root-caused).** The one landed entry is
`equiv datadog.Endpoint endpoint unwrap-empty-key`. On the 18
`datadog.Endpoint` events of `tck-test.jfr`, Java renders
`endpoint.=GET /actuator/health` and Go `endpoint=GET /actuator/health`:
identical values — confirmed by `jfr print` and the JDK consumer API, both
of which deliver the flat scalar string — differing only in the wrapper.
The field is a pooled `java.lang.String` (a primitive class with no metadata
fields), so the Java untyped map path must key its value under the synthetic
empty field name, while Go's `java.lang.String` pool special case returns
the scalar. The rule renames the empty key; the value stays compared. The
full proof, with the code lines on both sides, is the entry's comment block
in the allowlist itself.

**The one corpus exclusion.** `node-pool-dangling-name.jfr` is excluded by
exact name in `JavaGoDifferentialTest`: its undecodable pool entry makes
the Java parse refuse (`error=` on the Java side) while Go delivers all
events rendering the entry as `null` — a one-sided whole-recording refusal
the per-field allowlist grammar cannot key, and which must keep failing
loudly: tolerating a one-sided `error=` would gut the header validation that
catches stale and failed dumps. The divergence itself is documented under
[Differences from the Java parser](../../go-parser/README.md) in the Go
README and pinned by both parsers' own suites
(`UnindexedPoolReferenceTest.DANGLING_NAME` in parser-core,
`TestUndecodableEntryFailsOnResolutionTheSameWayEachTime` in go-parser).

**The parity relation.** Two different contracts, both alive.
`scripts/parity-check.sh` gates *change scope*: a production change to one
untyped parser must be considered for the other, with a `Parity:` statement
when it is not ported. The differential gates *behavior*: whatever each
side ships must parse the same bytes into the same values. The Go harness
deliberately lives in `go-parser/internal/differential/`, outside
`go-parser/jfr/`, so its existence is no one-sided production change and the
parity gate stays clean (AC-6.6).

**Cost and gating.** ~9 s warm locally over the 6 fixtures (measured in the
step-6 task reports; the Gradle side is dominated by compile/up-to-date
checks). The CI job is path-gated — it runs when `parser-core/`,
`parser-codegen/` or `go-parser/` changes, and on every non-PR trigger —
so a docs-only PR does not pay for it, and on failure it uploads
`parser-core/build/differential/` (both sides' dumps) for review. It cannot
live in `go-parser.yml`: that workflow is filtered to `go-parser/**` and
would never see a Java-side change (AC-6.5).

## Exploratory query checks

**What runs.** `:jfr-shell:exploratoryTest` (its own source set, `src/exploratoryTest`) reads every
query in the fenced code blocks of `doc/cli/JFRPath.md`, joins multi-line ones, and runs them in
batches through the shell jars users run, one JVM per batch:
`java -jar <shell> script - --continue-on-error`. Each query is preceded by `echo @@EXP <n>`, so
standard output splits into one answer per query; errors are read from the summary both shells end
a failed script with (`Line <n>: <message>`), which names the script line. Nothing states what a
query should answer: each check is a rule every answer must keep, so it finds defects no test was
written for.

**The four checks**, each one named dynamic test per query (so R6 compares them by name):

- *Examples run* — every example, as written, runs in both shells without an error. A query on an
  event type the recording lacks (`Event type '…' not found`) is not counted.
- *The shells agree* — `show <query> --format json` gives the same answer in both shells, on the
  committed recording and on the two-chunk `tck-test.jfr`. Answers are compared canonically: keys
  in the order printed (a column order is part of the answer; sorting them hid groupBy printing
  `count, key` streamed and `key, count` on rows), decimals to 10 significant digits, whole numbers exactly (2 is not 2.0), rows sorted
  unless the query orders them, a file the shell wrote (a flame graph) by its SHA-256.
- *Routes agree* — the first pipeline operator runs streamed over events, the rest on rows
  (`JfrPathEvaluator`). `| head(1000000000)` in front of it, or the base query in a variable and
  `show ${v} | …`, moves it onto rows and must not change the answer, in each shell. `decorateByTime`/
  `decorateByKey` must come first by design and are skipped.
- *Unknown names are rejected* — every function or operator name, named argument, `--option` and
  value of `agg`/`sortBy`/`asc`/`direction` in an example is misspelt in turn; the misspelt query
  must fail. Field names are not: a missing field reads as missing by design.

**Known findings.** `known-findings.txt` holds the checks that fail today, grouped under one
`#` reason per defect. A listed check must still fail; once a fix makes it pass, the suite fails
until its line is deleted, and `knownFindingsNameChecks` fails on a line that names no check — the
list only shrinks. A new failure is fixed, or root-caused and listed with its reason.

**Running it against another build.** `-PexploratoryJfrShellJar=<jar>`,
`-PexploratoryJafarShellJar=<jar>` and `-PexploratoryBackendJar=<jar>` point the checks at other
jars, such as a release or a base commit's build, to see which findings that build has; that is
how the suite proves itself (R5): on the jars of 48753a6, before the H1–H8 fixes, 42 checks fail,
the H2 template, H4 `agg=` and H8 root-word defects among them.

**What it does not cover.** Only JFRPath.md's examples, so a defect no example reaches is not
found: of H1–H8, the examples reach H2, H4 and H8 only. It reads no other guide, and no TUI.

## Concurrency: the processor-count matrix

**The hazard.** JFR chunk callbacks (`ChunkParserListener`, per-event
handlers) run concurrently on `StreamingChunkParser`'s per-parse pool of
`max(nproc-2,1)` threads. Listener state that looks single-threaded — one
plain instance field, one shared `ArrayList` — corrupts silently, and a
runner with one or two cores cannot reproduce the interleaving at all. The
Go parser already runs `go test -race` in CI; Java has no in-process
equivalent, so the matrix is the Java answer to the same threat: run the
existing determinism nets at both pool extremes instead of writing new
races-in-a-bottle.

**The matrix.** `-Pjafar.activeProcessorCount=N` (root `build.gradle`)
injects `-XX:ActiveProcessorCount=N` plus `jafar.expectedProcessors=N` into
every Test JVM — except `allocationTest*`, which keeps its own
`-XX:ActiveProcessorCount=4` pin (D9: pool = 2 = the two chunks of
`tck-test.jfr`). Every covered class calls test-support's
`ProcessorCount.assertExpected()` from `@BeforeAll`: it asserts the expected
value arrived and always prints
`availableProcessors=<n> expected=<N|unset> pool=<max(n-2,1)>` to real
stdout, which the JUnit XML records in its system-out. That audit line is
the R9 proof that the flag reached the forked JVM — the CI job greps every
covered class's XML for it, fails naming any class whose line is missing,
and the trailing space in the needle pins `=1` against `=16`.

**What runs at both counts.** The three shell determinism nets
(`MultiChunkDeterminismTest`, `ConstantPoolChunkLocalityTest`,
`JFRSessionDeterminismTest`), the pool-mirror abort tests
(`EventDecodeFailureTest`, `GeneratedEventDecodeFailureTest`), the JFR
golden dumps — their digests are identical at `=1` and `=16` — the
shared-`ParsingContext` stress test, `TypedTypeFilterChunkRaceTest`, and the
recording index's tests (`RecordingIndexTest`, `IndexSkippingTest`: the index
builder accumulates on every chunk thread), on both untyped readers: parser-core
runs them with the generic reader, and parser-codegen's
`GeneratedRecordingIndexTest` and `GeneratedIndexSkippingTest` inherit them and
run them with the generated one, next to `GeneratedIndexDifferentialTest` (index
answers against a full generic-reader scan of every repository recording).

**The stress test.** `SharedParsingContextStressTest` (parser-codegen) runs,
through one shared `ParsingContext`, N=8 concurrent parses of `tck-test.jfr`
(half typed, half untyped) released together by a `CyclicBarrier`, R=3
rounds. Each parse's per-chunk event sequences must `equals` a
fresh-context reference exactly — bucketed by chunk ordinal, written only by
the chunk's own pool thread — with no sleeps and no timing assertions;
`@Timeout(10, MINUTES)` is a hang guard only.

What the parses share: the typed ones, the context's `TypedParserContextFactory`
and the process-wide `GlobalHandlerCache`; the untyped ones, the context's one
`UntypedDeserializerCache` (`ParsingContextImpl.untypedContextFactory`). The
stress test does not check that the cache is one instance — a parse with a
cache of its own produces the same events. `SharedUntypedDeserializerCacheTest`
does: it reads the cache instance off each chunk context and asserts a second
parse generates nothing.

> **Case file — the shared cache that was not shared.** Until that test
> existed, `untypedContextFactory` returned a new factory, with a new cache,
> on every `run()`. The stress test, this section and three Javadocs described
> a cache shared through the `ParsingContext`; what the untyped half stressed
> was the sharing between the chunk threads of one parse. Nothing was red: the
> assertion compares events, and events are the same either way. Against that
> code 7 of the new test's 12 cases fail, each on
> `both parses must carry the context's one cache`. **When a test's name says
> "shared", assert the identity of the shared thing.**

**The typed failure this section used to call standing.** The stress test
could fail on a *typed* parse: `round 3 parse 4 (typed): chunk 1 differs …
expected … when=After GC … but was … when=null` — seen once in 7 runs at
`=16` on a 4-core host, and recorded here as cause unknown. The cause is the
race the next paragraph describes, fixed in `TypedJafarParserImpl` (#211): it
needs no untyped parse and no shared `ParsingContext`, which is why 8
concurrent typed-only parses, each with a context of its own, showed it too.
With the fix the stress test and `TypedTypeFilterChunkRaceTest` passed 300
consecutive runs at the default count on 4 cores.

**The typed type-filter race test.** `TypedTypeFilterChunkRaceTest`
(parser-codegen) provokes a race the stress test caught only once in 16
and once in 18 consecutive local runs: `TypedJafarParserImpl` kept the set
of types its handlers reference in one field shared by the chunk threads of a parse, so the set computed from a
chunk that does not declare a type (`tck-test.jfr` chunk 2 has no
`jdk.types.GCWhen`) could decide which constant pools another chunk indexed,
and that chunk's references read as `null`. The test parses the recording 60
times with two chunk threads and compares every `when()` of
`jdk.GCHeapSummary` with a one-thread parse. It brings the two threads to
the computation together through a handler factory's `bind` callback (the
class comment says how) and asserts that this line-up happened in all 60
parses, so losing the seam fails the test instead of weakening it. It asks
for two chunk threads itself (`withParallelism(2)`), so both matrix cells
exercise the same interleaving; it is in the matrix for the audit line and
because the fix must hold at both counts. Without the fix it failed in 30 of
30 runs (20 at the default count on 4 cores, 5 at `=1`, 5 at `=16`), each
with "1892 of 1892 values are null", first at attempt 1 to 14 of 60. Its
companion `TypedChunkTypeFilterTest` pins the cause without the interleaving:
every chunk has a filter built from its own metadata.

**The recorded fire cases (R5).** Both recorded races are probabilistic; each
was re-run until it failed, then reverted (sha-verified against the
pre-mutation file):

- *The shared per-chunk list (AC-5.2).* Feeding `JafarSources`'
  `loadAllClasses` `PerChunk` collection one shared unsynchronized
  `ArrayList` fails at `=16`:
  `MultiChunkDeterminismTest.allClassesAreStable` — "run 27 of 200 differs
  from run 1: element 9: {id=178, name=java.lang.Class, …} vs {id=7,
  name=jdk.ResidentSetSize, …}" (2 failures in 6 mutation runs). **At `=1`
  the same mutation stayed green** — recorded, and the reason the matrix
  needs both cells: a single-core runner is blind to this class of race.
- *The shared deserializer cache (AC-5.3).* Making
  `UntypedDeserializerCache`'s delegate a plain `HashMap` fails the stress
  test at the default 16-core host (pool = 14) with
  `IOException: … java.util.ConcurrentModificationException` from
  `EventStreamGenerated.shared` on a chunk pool thread (2 failures in 5
  mutation runs). The `=1` outcome of that specific mutation was not
  separately recorded (R8): with pool = 1 each parse's chunks are
  serialized, so the same blindness as the first case is expected.
  This was recorded while each untyped parse still had its own cache (see the
  case file above), so the race it caught was between the chunk threads of
  one parse; the mutation has not been re-run since the cache became one per
  context (R8).

**Times.** Measured warm, as separate invocations, in the step-5 task
reports: the determinism nets 10 s at `=1` / 6 s at `=16`; the abort + golden
suites ~4 s / ~3 s; the stress test ~8 s / ~7.3 s (5.5 s test method). The
single combined invocation the `concurrency-matrix` job runs has not been
measured locally — T31 is a Gradle-free task in a wave whose Gradle slot
belonged to another task — so its wall time lands with the first CI run,
and the coordinator re-runs the exact command in Verification (R4).

**The advisory half.** The review-time hazard lint (AC-5.4, Q12) is written
down in
[the verify-change skill](../../.agents/skills/verify-change/SKILL.md):
a field touched in a `ChunkParserListener` callback must be keyed by
`getChunkIndex()` or be thread-confined. It is deliberately not a CI check —
no static race checker owns this codebase's deliberately concurrent
design; the matrix is the gate, the lint is the review judgment.

## Nightly (advisory)

The scheduled workflows are nets, not gates (principle 4): they run overnight
and on demand, their findings are reports for humans, and nothing they find
blocks a PR. A workflow in this section therefore has no table row — the
table is the PR-blocking contract, and a scheduled run cannot see a PR.

### JMH trend — [`nightly-jmh.yml`](../../.github/workflows/nightly-jmh.yml)

**Triggers.** Nightly at 03:41 UTC (off the hour, out of the scheduling
stampede), `workflow_dispatch` with an input `jmh_args` (default
`-wi 2 -i 5 -f 1`; a dispatch run can pass a shorter or longer sweep), and
every push to a branch named `nightly/**`. That last trigger is how a
workflow is exercised before it reaches the default branch:
`workflow_dispatch` only works for workflows already on the default branch —
the same pattern as `go-parser-bench.yml`'s `bench/**`.

**What runs.** Two whole JMH task sets and one benchmark class of a third, with
their JSON output pinned by `-rff`:

```bash
mkdir -p build/jmh
./gradlew --no-daemon :parser-core:jmh -PjmhArgs="-rf json -rff build/jmh/parser-core.json <JMH_ARGS>"
./gradlew --no-daemon :pprof-parser:jmh -PjmhArgs="-rf json -rff build/jmh/pprof-parser.json <JMH_ARGS>"
./gradlew --no-daemon :parser-codegen:jmh -PjmhArgs="-rf json -rff build/jmh/parser-codegen-pushdown.json <JMH_ARGS> QueryPushdownBenchmark"
```

The third line runs `QueryPushdownBenchmark` only (the trailing JMH regex):
what a one-type or time-bounded query costs with and without the parser's type
filter and chunk skipping, on a 32-chunk recording it generates per trial. The
rest of `:parser-codegen:jmh` has never run here and is left out, and it shows:
`BuildTimeHandlerBenchmark` sat broken without anyone noticing — two methods
failing on their first event, the others measuring the build-time handlers
under "runtime" labels (case file in
[Verification.md](Verification.md#r9-inspect-the-payload-not-the-exit-status)).
Wiring it in would need `--require` for each of its `method` × `decoder`
records, because its trial teardown throws when the decoding class does not
match the `decoder` parameter, and a throwing benchmark disappears from the
JSON (next paragraph). Its `coldStartParse` is single-shot over 20 forks per
`decoder`, so a trend run would pass no `-f`, which overrides those forks. With the
default `-wi 2 -i 5 -f 1` this step took 467 s locally on 4 processors and
produced 16 records.

**A benchmark that throws disappears, quietly.** `QueryPushdownBenchmark`
checks what it counted against its recording's known shape and throws on a
mismatch. JMH then leaves that benchmark out of the result JSON and the Gradle
task still exits 0: with the expected count made wrong on purpose, the log held
`IllegalStateException: Counted 20 events of bench.Rare, expected 22`, the JSON
was `[]`, and the exit status was 0. Beside the other modules' result files the
trend script would have printed a shorter table and exited 0. So the trend step
passes `--require QueryPushdownBenchmark.<method>` for each of its six methods,
and `jmh_trend.py` exits 2 when one has no record.

The tasks are JavaExec with the repo root as their working directory, so the
benchmark `@Param` fixture paths resolve and the results land in
`build/jmh/<module>.json` — and JMH does not create the result file's parent
directory, hence the `mkdir`. Locally the same commands were executed with
the short sweep `-wi 0 -i 1 -f 1 -r 1s` (they are the manual commands in
[PERFORMANCE.md](../../PERFORMANCE.md)): the pprof-parser run produced real
records, and the parser-core run produced an **empty result JSON** — its
benchmark class was missing its `@Setup`, every iteration NPE'd and JMH
swallowed the failures (the Gradle task still exited 0). That is exactly the
lie the trend script's unusable-data guard exists for; the benchmark was
fixed afterwards (5473/21765 ops/s on the fixed class), so the empty-result
guard is today exercised by the trend script's own tests rather than by a
live benchmark.

**Artifacts.** `build/jmh/*.json` is uploaded as `jmh-results` (90-day
retention, `if: always()`). The next run fetches the previous *successful*
run's `jmh-results` with the runner's own `gh` (`gh run list --workflow
nightly-jmh.yml --status success -L1 --json databaseId --jq '.[0].databaseId // ""'`,
then `gh run download`, with `GH_TOKEN: github.token`), and pipes
`python3 scripts/jmh_trend.py --current build/jmh [--previous …]` into
`$GITHUB_STEP_SUMMARY`: benchmark, params, score ± error, unit and Δ% per
benchmark, keyed on benchmark+params (JMH's own grouping). A missing or
expired previous artifact is not an error — the report says "no baseline".

**Advisory by design.** The trend script exits 0 on *any* timing change — a
50% regression is still 0 — because a wall-clock gate would be flaky or
inert. Exit 2 is reserved for unusable result data (unparseable JSON, a
record lacking `benchmark` or `primaryMetric`, a non-numeric score, a
current run with no result JSON at all): that is a pipeline bug, not a
performance statement, and only that fails the workflow. A benchmark named
with `--require` that has no record in the current run is the same kind of
bug and the same exit 2, and so is a `--ratio` the current run cannot provide.

**Read the ratios before the deltas.** The first two runs of this workflow
with `QueryPushdownBenchmark` in it ran the same commit an hour apart
(runs 43743265238 and 43749673029, `76099c1`) and every one of the 20 scores
moved, in the same direction, by 10% to 32%: the second job landed on a faster
runner. Against the scheduled run before them the first showed −46% on
`StreamingChunkParserIoBenchmark.parseViaPath` and +45% on
`PprofParserBenchmark.parseFile`, in a module no commit in between had
touched; measured on one machine, the two commits did not differ. A score's
delta against the previous night therefore mostly says which machine the job
got.

`jmh_trend.py --ratio 'LABEL=NUM/DEN'` adds a second table that divides two
results of the same run, paired on the parameters both have, with the previous
run's ratio and the change next to it; a side can be narrowed with
`[param=value,...]`. The nightly reports four: the type filter's speedup, its
cost over decoding nothing, a range covering half the chunks over reading them
all, and skipping every chunk over reading only headers. Across the same two
runs these 14 ratios moved by 0.1% to 14.9%, half of them by less than 4%, in
both directions. That is steadier than the scores, not steady: a ratio's delta
is where to look first, and still not a verdict.
`scripts/tests/test_jmh_trend.sh` (part of `run_all.sh`) proves each rule on
the real JMH payload shape — the numbers nest under `primaryMetric`, and
`scoreError` can arrive as the string `"NaN"`.

**R8 — what is not verified before merge.** The `schedule` and
`workflow_dispatch` triggers, the GitHub-side `gh run download` and
artifact plumbing, and the run-summary rendering execute only on GitHub
runners, after the workflow reaches the default branch. What was verified
pre-merge: the JMH commands locally with the short sweep (real records for
pprof-parser; the parser-core empty-array finding and fix above), the trend
script over the real JSON — including a doctored previous run for the Δ%
path — the hermetic test suite, and the YAML parse. The first scheduled run
is the first real execution.

It was, and it failed: the "Fetch previous results" step carried
`--jq '.[0].databaseId || ""'`, and jq has no `||` — the alternative
operator is `//`. `gh` answered `failed to parse jq expression (line 1,
column 18)`, `set -e` ended the step, and every nightly was red from the
first one, with both benchmark steps green above it. The expression is now
`// ""`, and the part of this gap that *can* be closed before merge is
closed: `scripts/tests/test_workflow_jq.sh` (in `run_all.sh`, so on every
PR) compiles every `--jq '…'` expression in `.github/workflows` with `jq`
and fails on a compile error, or on an expression it cannot extract. What
it does not cover is unchanged: the `gh` calls themselves, the artifact
download, and the triggers still execute only on a runner.

### Jazzer fuzz — [`nightly-fuzz.yml`](../../.github/workflows/nightly-fuzz.yml)

**Triggers.** Nightly at 02:17 UTC (off the hour, out of the scheduling
stampede), `workflow_dispatch` with an input `max_duration` (default `5m`;
a dispatch run can pass a shorter bound for a quick check), and every push
to a branch named `nightly/**` — the same pre-merge mechanism as the JMH
workflow above.

**What runs.** One coverage-guided Jazzer session (`JAZZER_FUZZ=1`) per
step-4 fuzz target — currently
`io.jafar.parser.fuzz.UntypedParserFuzzTest.parseUntyped`,
`io.jafar.parser.fuzz.RecordingIndexFuzzTest.readIndex` and
`io.jafar.parser.fuzz.RecordingIndexFuzzTest.readIndexBody` — because Jazzer
fuzzes exactly one `@FuzzTest` per run (its `AgentConfigurator` refuses a
second fuzz test in the same JVM), so the targets are looped outside
Gradle:

```bash
JAZZER_FUZZ=1 ./gradlew --no-daemon :parser-core:test \
  --tests 'io.jafar.parser.fuzz.UntypedParserFuzzTest.parseUntyped' \
  -Pjafar.fuzz.maxDuration=<DURATION> --rerun
```

The workflow then runs `:parser-core:differentialTest` (the nightly always
carries the Java/Go differential, spec Q15) after `setup-go` 1.24, since
that task needs Go on PATH and plain `build` cannot assume it. A target
whose oracle catches an escape exits nonzero; the loop records that and
still runs the remaining targets, then fails the step — the differential
and the artifact uploads run either way (`if: always()`).

**The session bound.** `@FuzzTest(maxDuration)` defaults to `"5m"` in
jazzer-junit 0.30.0 and is only a fallback: Jazzer resolves the bound from
the `jazzer.max_duration` system property (or `JAZZER_MAX_DURATION` env)
first, and applies the annotation value only when that option is still at
its default. `parser-core/build.gradle` therefore wires
`-Pjafar.fuzz.maxDuration` (default `5m`) to that system property, and the
annotation stays bare. `UntypedParserFuzzTest.sessionBoundIsWiredToTheTestJvm`
is the wiring's permanent fire proof: it reads the value back through
Jazzer's own option parser (`Opt.maxDuration`, from a private class loader,
so the read does not freeze the option for the session) and fails unless
Jazzer sees what the build set; it also refuses the two values that would
silently *unbound* a session — an empty string (Jazzer: unlimited) and a
zero duration (libFuzzer's `-max_total_time=0` means no limit). The
override flows through `Opt.maxDuration` to libFuzzer's
`-max_total_time=<seconds>`.

> **Case file — a knob nobody turned.** Until December 2026 the build set
> `jazzer.max.duration`. Jazzer's property for its `max_duration` option is
> `"jazzer." + "max_duration"`, underscore kept, so the dotted name was never
> read: every session ran the annotation's five minutes, whatever
> `-Pjafar.fuzz.maxDuration` or the workflow's `max_duration` input said. The
> 301 s sessions above were that default, and the "90 s" keep-going session
> that took 333 s was bounded by the same five minutes, not by 90 s (the
> 30 s run found its escape in 19 runs, before any bound mattered). The fire
> proof only checked that the build had set
> the property it named. Found by asking for 25 minutes and getting
> `Done 759106 runs in 301 second(s)`. Ask the consumer what it read, not the
> producer what it wrote (R9).

**Artifacts, and why nothing is committed (AC-7.1, Q11).** Crash inputs
land where Jazzer's `artifact_prefix` points — the **committed corpus
directory** under
`parser-core/src/test/resources/io/jafar/parser/fuzz/UntypedParserFuzzTestInputs/`
(so a committed crash would be replayed as a regression test on the next
build) — and the coverage-guided corpus grows under
`parser-core/.cifuzz-corpus/`. The workflow uploads both as artifacts
(`jazzer-crash-inputs`, `jazzer-generated-corpus`; 90-day retention,
`if: always()`, `if-no-files-found: warn` — no crashes is the healthy
case) and commits **nothing**. A human takes it from there: minimize the
crash input, add it to the committed corpus by a visible hand edit, and pin
the escape in `known-escapes.txt` exactly as the oracle's failure message
names it (`<sha256> <delivered-throwable>` with a `# reason:` comment).
That keeps the regression replay green; it does not make the next
session green (see [Known escapes](#known-escapes-i1)) — only a parser
fix does, and that is a parser change like any other, with its parity
outcome.

**It finds real things — and was red from its first night for that
reason.** The first local session (`-Pjafar.fuzz.maxDuration=30s`) found
a D4 escape in 19 runs: an input whose parse escaped as `IOException`
wrapping a `java.nio.BufferUnderflowException` root. It was recorded
here and left unfixed, so every scheduled run on `main` failed within
seconds of starting — run 43578193406 wrote its crash input after 20
executions (sha256 `0931b392…2cd2`: one byte left over after the chunk,
read as a chunk header). That was the net reporting a real finding, not
a flake, and the fix was in the parser: it now validates the sizes,
counts and offsets it reads, as the Go parser already did (the checks
are listed in the CHANGELOG entry and pinned by
`MalformedRecordingTest`). Three things that only showed up by running
real sessions against the fix:

- **Run more than one.** The first full session after the chunk-header
  and bounds checks ran 58,406 executions — against 20 before — and
  then found a string-table entry that is a *null* string being used as
  an element name (`NullPointerException`). The second, with that
  fixed, completed: 208,130 executions in 301 s, no finding; a third,
  started from an empty generated corpus as a runner does, 211,090 in
  301 s. A session that dies early says nothing about what lies behind
  the first defect.
- **A hang poisons the session's speed.** While the size-0 chunk loop
  existed, each input that reached it cost the full
  `jafar.fuzz.inputTimeoutMs` and left a thread spinning; a 90 s
  keep-going session took 333 s for 528 executions (1.6 exec/s, against
  ~690 exec/s once the loop was gone).
- **`JAZZER_KEEP_GOING=N` does not survey findings.** Every oracle
  failure is thrown from the same line, so Jazzer deduplicates them into
  one: a keep-going session reported one escape and one slow unit. To
  enumerate distinct defects, replay inputs through a throwaway `main`
  that buckets by root-cause class and top `io.jafar` frame.

**R8 — what is not verified before merge.** The `schedule` and
`workflow_dispatch` triggers, the GitHub-side artifact upload, and the
runner's Go/JDK setup execute only on GitHub runners, after the workflow
reaches the default branch. What was verified pre-merge: the exact fuzz
command locally at `30s` (real coverage-guided output; the escape above is
its finding), the crash and corpus file locations on disk, the wiring fire
proof, the YAML parse, and `:parser-core:differentialTest` green. The
first scheduled run is the first real execution on a runner.
