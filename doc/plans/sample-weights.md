# Sample weights in compare (decision D6)

Status: decided 2026-12-11 (W1 = A2, W2 = B2, W3 = C2) and built; section 5 records the decisions
and what each changed, section 6 what was and was not verified. Sections 1 to 4 are the proposal as
it was written, before the decisions.

Decision D6 of [cross-format-compare.md](cross-format-compare.md) kept "every JFR sample weighs 1"
for v1 and deferred weights. Two findings from real profiles (that plan's section 10) wait on it:
async-profiler's wall-clock events, and the allocation leaf frame. This note says what each source
records, what compare does with it today, and what it could do.

## 1. What compare does today

- **JFR** (`JfrCompare`): every event of the selected type adds 1 to its frames' counts, and 1 is
  also its observation count (`JfrCompare.java:30`: "Every execution sample weighs 1: a
  `datadog.ExecutionSample`'s `weight` field is not read"). The JFR event types it recognises as
  samplers are fixed (`SamplerKind.forJfrEventType`, `SamplerKind.java:51-64`).
- **pprof and OTLP**: a sample's value is its weight (shares), and observation counts come from a
  separate source when one exists (`PprofProfileReader.countSource`, `OtlpProfileReader.countSource`).
  `RecordingProfile` already keeps weights and counts apart, and the significance test uses only
  counts (cross-format-compare.md, section 4).

So the machinery for "weight for shares, count for significance" exists; only the JFR reader does
not use it.

## 2. The sources

| Source | Field | What it is (evidence) | Today |
|---|---|---|---|
| async-profiler JFR, `profiler.WallClockSample` | `samples` (unsigned int) | Wall-clock samples of one thread folded into one event. `pprof-shell/src/test/resources/real/ap-wall.jfr`: 296 events, `sum(samples)` 945; its `jfrconv` pprof conversion has 945 samples. | Not a recognised sampler type (absent from `forJfrEventType`), so a JFR wall profile from async-profiler cannot be compared at all; counting 1 per event would undercount by about 3x on this file |
| Datadog JFR, `datadog.ExecutionSample` | `weight` | Not established here. Likely a per-sample weight from the profiler's sampling interval; no fixture and no producer documentation was checked. | Ignored; every event weighs 1 |
| JDK JFR, `jdk.ObjectAllocationSample` | `weight` (bytes) | The JDK's estimate of bytes allocated since the previous sample, by the JFR documentation of the event; not checked against a fixture here. | Compared only as `ALLOC_COUNT`, one per event |
| async-profiler pprof/OTLP allocation profiles | leaf frame | The leaf is the allocated class (`byte[]`, `java.lang.String`), above the allocating method (cross-format-compare.md, section 10). A JFR allocation event's leaf is the allocating method. | Self-time rows of a JFR-against-pprof allocation compare do not line up |

## 3. Options

**A. Wall-clock samples folded into one event (`profiler.WallClockSample`).**
- A1. Leave it unsupported.
- A2. Recognise it as `WALL` and use `samples` as both the weight and the observation count: each
  folded sample is one observation, which is what the pprof conversion counts. A JFR wall profile
  from async-profiler would then compare against its own pprof conversion row for row.

**B. A weight field that is not a count (`datadog.ExecutionSample.weight`,
`jdk.ObjectAllocationSample.weight`).**
- B1. Keep counting events (today).
- B2. Use the field as the weight (shares) and keep 1 per event as the observation count, the same
  split pprof's `cpu/nanoseconds` with a `samples/count` partner already gets. This changes
  `jfr_compare` shares for recordings with such fields.
- B3. Like B2, but only behind an option (`--weight-field` / `weightField`), default off.

**C. The allocation leaf frame.**
- C1. Leave it; document that self-time rows of a JFR-against-async-profiler allocation compare do
  not line up (inclusive rows of methods do).
- C2. For async-profiler pprof/OTLP allocation profiles, drop the allocated-class leaf frame, so the
  leaf is the allocating method as in JFR. Detecting it needs a rule: the profile looks
  JVM-originated, the sampler kind is allocation, and the leaf is a class name with no method
  (a frame whose key has no `.method` part, or an array type like `byte[]`).
- C3. The other way: add the allocated class as a leaf on the JFR side from the event's
  `objectClass`.

## 4. Recommendation

- **A2.** It is the only way to compare async-profiler's JFR wall output at all, the evidence
  (945 = 945) is on file, and it changes nothing that works today.
- **B3 now, B2 later.** The Datadog `weight` semantics are not established here, and B2 would change
  `jfr_compare` output for every Datadog recording; an option lets users try it while a Datadog
  fixture and documentation are found. For `jdk.ObjectAllocationSample`, include it in the same
  option; whether its `weight` is bytes as expected is to be checked against a real recording
  before any default changes (section 6).
- **C1 now.** C2's detection rule is a heuristic that could drop a real frame; C3 changes JFR keys.
  Revisit with a JFR allocation recording and its async-profiler conversion side by side.

## 5. Decided 2026-12-11

The maintainer chose A2, B2 and C2 (not the B3 and C1 recommended above). All three are in
`shell-core`'s compare and its two non-JFR readers, so `jfr-shell compare`, `jafar-shell compare`,
`jfr_compare` and `profile_compare` all get them: every one reads a JFR side through
`JfrCompare.profile` and a pprof or OTLP side through `PprofProfileReader` or `OtlpProfileReader`.

1. **W1 = A2.** `SamplerKind.forJfrEventType("profiler.WallClockSample")` is `WALL`, and
   `JfrSampleWeight` gives its unsigned `samples` field as both the weight and the observation count
   (an `Integer` is read unsigned). `JfrCompare` picks the type when a recording has no
   `jdk.ExecutionSample`, `datadog.ExecutionSample` or `jdk.NativeMethodSample` (the shared
   `detectExecutionEventType`, which other analyses use and count one per event, is unchanged).
   `ap-wall.jfr`: 296 events, 945 samples and 945 weight, and the same leaf and inclusive counts and
   weights, frame for frame, as `ap-wall.pb.gz` (`RealProfilesCompareTest`). That conversion names
   its column `cpu`, so the pair now needs `--allow-mixed-samplers` (WALL against CPU); before, it
   was compared with a "sampler kind not recognised" note and 296 against 945 samples.
2. **W2 = B2.** `jdk.ObjectAllocationSample` and `datadog.ExecutionSample` are weighed by their
   `weight` field, with one observation per event, so significance still counts events.
   `jdk.ObjectAllocationSample`'s weights are bytes, so its kind is now `ALLOC_BYTES` (it was
   `ALLOC_COUNT`): against async-profiler's `allocations/count` it is refused as a different
   sampler unless mixed samplers are allowed, and against `alloc_space` it compares. On
   `jdk-alloc-sample.jfr` (section 6) the thread that allocated 62.03% of the bytes has 61.88% of
   the weight and 80.67% of the events. On `tck-test.jfr` every `datadog.ExecutionSample` weight is
   1, so nothing changes there.
3. **W3 = C2.** `AllocatedClassLeaf` drops the leaf of every stack of an async-profiler allocation
   profile when, over the whole selected profile: the sample type is `allocations` or
   `object_sampler`; every leaf is a class-shaped name (Java identifiers joined by dots, optional
   `[]` pairs, optional `_[i]`/`_[k]` mark, nothing else) at line 0; and no leaf name appears as a
   caller anywhere. The side's `sampleTypeChosen` says it was dropped. What the files hold:

   | Writer | Allocated-class frame |
   |---|---|
   | `jfrconv` 4.1 and 4.6, pprof | every stack: `byte[]`, `java.lang.String`, `java.lang.Object[]`, dotted where methods are slashed, line 0 |
   | async-profiler 4.6 agent, OTLP | every stack: the same names with `_[i]` (no `_[k]` in the fixture), line 0 like every frame |
   | `jfrconv` 4.6, `-o otlp` | none: the leaves are the allocating methods, with line numbers |
   | async-profiler's JFR (`jdk.ObjectAllocationInNewTLAB`) | none: the class is the event's `objectClass` |

   `ap-alloc.jfr` (now checked in) against `ap-alloc.pb.gz`: identical leaf and inclusive counts
   over 1,430 samples; against `conv-alloc.otlp` (its `jfrconv -o otlp` conversion): identical,
   with nothing dropped.

4. **W4 (decided 2026-12-12 with the maintainer, after section 6's reading of the producer):**
   `datadog.MethodSample` is weighed and counted by its `weight` field, as W1 does for
   `profiler.WallClockSample`: from java-profiler 1.46.0 on, one event folds that many wall-clock
   samples. Its kind stays `WALL` and its unit `count`.

A JFR side weighed by a field names it in the text output (`profiler.WallClockSample (weights and
counts: the samples field ...)`). Its JSON keys are unchanged: `jfr_compare` promises a JFR side
exactly the keys it has always had.

## 6. Verified, and not

Verified:

- **`profiler.WallClockSample.samples`** against `ap-wall.jfr` and its `jfrconv --wall` pprof
  conversion: 296 events, `sum(samples)` 945, and the conversion's 945 samples land on the same
  frames.
- **`jdk.ObjectAllocationSample.weight` is bytes, and its share is the byte share.** The metadata
  of the recordings checked declares it `@DataAmount("BYTES")` ("Sample Weight", "Aggregating the
  weights ... gives a statistically accurate representation of the allocation pressure"). No
  checked-in fixture had any of these events (`tck-test.jfr` declares the type with none), so a
  recording was made: `shell-core/src/test/resources/compare/jdk-alloc-sample.jfr`, JDK 21, two
  threads allocating known byte totals (the program, settings and output are beside it). Per
  thread, the weight share matched the bytes to 0.15 points (61.88% against 62.03%); the event share
  was 80.67%. The weights summed to 93% of the bytes the program counted, the same 93% on both
  threads. A three-second run of the same program not kept in the repository matched to 0.1
  points per thread (59.2% against 59.3%; events 86.0%), its weights summing to 94% of the bytes;
  a single-threaded run's weights summed to the bytes counted within 0.1%.
- **`datadog.ExecutionSample.weight` in the one Datadog recording at hand**, `tck-test.jfr`
  (ddprof 1.34.0, `cpuEngine` CTimer, `cpuInterval` 10): all 14,202 values are 1 (`stats(weight)`:
  min 1, max 1). The field has `@Label("Sample weight")` and no unit annotation. Its
  `datadog.MethodSample` also has a `weight`, all 12,813 equal to 1 (weighed since W4).
- **`datadog.ExecutionSample.weight` is always 1 in the producer's source**, so a weight above 1
  does not arise. Read in `DataDog/java-profiler` (`ddprof-lib/src/main/cpp`) at `v_1.34.0`,
  `v_1.40.0`, `v_1.45.0`, `v_1.46.0`, `v_1.50.0`, `v_1.53.0` and `main` at `044dc72f` (2026-12-11):
  `Recording::recordExecutionSample` writes `event->_weight`, `ExecutionEvent()` initialises
  `_weight(1)` (`event.h`), and none of the CPU engines that build the event (`ctimer_linux.cpp`,
  `itimer.cpp`, `perfEvents_linux.cpp`) assigns it. B2 therefore changes no `datadog.ExecutionSample`
  share in any recording from those versions.
- **`datadog.MethodSample.weight` is a count of wall-clock samples from `v_1.46.0` on.**
  `Recording::recordMethodSample` writes the same field. Up to `v_1.45.0`, `wallClock.cpp` sets it
  to 1; from `v_1.46.0` it is `precheck.unowned_weight`, which is
  `ThreadFilter::Slot::consumeUnownedBlockedWeight()`: 1 plus the wall-clock samples of a blocked
  thread skipped since the last one recorded (`shouldRecordUnownedBlockedSample` records one in
  `kUnownedBlockedFallbackRatio` = 10 and adds 1 to the pending weight for each skipped one);
  a "flush" event carries the pending weight of the tail. So, like async-profiler's
  `profiler.WallClockSample.samples` (W1), one event can stand for several samples. Weighed and
  counted since W4; `tck-test.jfr` (1.34.0) has only weights of 1, so no recording at hand shows
  the difference, and the synthetic test `aDatadogMethodSampleWeighsAndCountsItsFoldedSamples`
  carries it.
- **`jdk.ObjectAllocationSample` attribution within one thread**, on a checked-in recording,
  `shell-core/src/test/resources/compare/jdk-alloc-interleaved.jfr` (program, command and output
  beside it): one thread alternating one 64 KiB array and 344 64-byte arrays, so 70.43% of the
  bytes are in the large ones. The weight gives them 52.79% and the events 54.00%; three more runs
  of the same program, not kept, gave 53.28%, 71.42% and 63.37% of the weight (events 52.67%,
  63.82%, 66.67%). The JDK charges the bytes since the thread's previous sample to the one
  allocation sampled, so per-stack shares within a thread are unreliable when allocation sizes
  interleave, in either direction, and the weight was nearer the bytes than the events in two of
  four runs. Between threads it matched to 0.15 points (above). An earlier run of a similar
  program, not kept, gave 93.2% of the weight against 70.6% of the bytes.
- **The allocated-class frame** in every async-profiler file named in the W3 table: in pprof the
  class frame's function has no file and its location line 0, address 0 and no mapping; `jfrconv --alloc` of
  `ap-alloc.jfr` today reproduces the checked-in `ap-alloc.pb.gz` byte for byte (after gunzip), so
  the two are one run.

Not verified:

- **Against a pprof or OTLP conversion** for either W2 type: none exists in the repository, and
  async-profiler's converters were not run on a JDK `jdk.ObjectAllocationSample` recording.
- **Other producers** that fold samples as async-profiler's wall mode does, or that add an
  allocated-class frame: only async-profiler 4.1 and 4.6 were checked. The agent's `_[k]` mark
  on an allocated class (outside a TLAB) is in no fixture; it is accepted on the strength of
  `FrameNames.FRAME_TYPE_SUFFIX`'s description of the agent's marks.
- **A W3 profile with only some stacks ending in a class.** The rule then drops nothing; no writer
  checked does that.
- How often JFR allocation recordings are compared in practice.
