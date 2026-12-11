# Sample weights in compare (decision D6)

Status: proposal, 2026-12-11. Nothing here is built. Section 5 lists the decisions for the
maintainer.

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

## 5. Decisions for the maintainer

1. **W1.** `profiler.WallClockSample`: A1 or A2? Recommend A2.
2. **W2.** Weight fields that are not counts: B1, B2 or B3? Recommend B3.
3. **W3.** The allocation leaf frame: C1, C2 or C3? Recommend C1.

## 6. What I did not verify

- The meaning of `datadog.ExecutionSample.weight`: no fixture, no producer documentation read.
- `jdk.ObjectAllocationSample.weight` against a real recording.
- Whether other producers fold samples the way async-profiler's wall mode does.
- How often JFR allocation recordings are compared in practice.
