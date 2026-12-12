# Compare fixtures

## `jdk-alloc-sample.jfr`

A real JDK recording of `jdk.ObjectAllocationSample` only, made to check what the event's `weight`
field measures (decision D6 W2 in `doc/plans/sample-weights.md`). Read by `JfrCompareTest`.

Made on 2026-12-11, Linux x86_64, Ubuntu OpenJDK 21.0.12 (`21.0.12.1+1-1-24.04.4`), from an empty
`/tmp/allocfix` with `JAVA_TOOL_OPTIONS` unset. [`alloc.jfc`](alloc.jfc) enables only
`jdk.ObjectAllocationSample` (stack traces on, the default throttle of 150/s), so the recording
holds no system property, environment variable, command line or process list.

```bash
javac -d classes AllocThreads.java
java -Xmx256m -XX:StartFlightRecording=settings=alloc.jfc,filename=jdk-alloc-sample.jfr \
     -cp classes AllocThreads 2
```

[`AllocThreads.java`](AllocThreads.java) runs `big()` (64 KiB arrays) and `small()` (64-byte
arrays) on two threads for two seconds and prints the bytes each allocated, counting a 16-byte
array header. This run printed:

```
big bytes   10562787072
small bytes 6465781760
```

so `big()` allocated 62.03% of the bytes.

| | Events | `sum(weight)` |
|---|---|---|
| All | 300 | 15,871,093,560 (the program counted 17,028,568,832: 93%) |
| Leaf `AllocThreads.big` (thread `big`) | 242 (80.67%) | 9,821,000,640 (61.88%) |
| Leaf `AllocThreads.small` (thread `small`) | 57 (19.00%) | 6,031,254,992 (38.00%) |
| Leaf `jdk.internal.util.ReferencedKeyMap.lookupKey` (thread `main`) | 1 | 18,837,928 |

The weight's share matches the bytes each method allocated to 0.15 points; the event count's share
is 18.6 points off, because the JDK throttles the event by rate, not by bytes.

| File | Bytes | sha256 |
|---|---|---|
| `jdk-alloc-sample.jfr` | 118,192 | `f15272930324eccde32eab0c2ba1413cf68023cc6b62df8ca15414a204bda315` |

## `jdk-alloc-interleaved.jfr`

A real JDK recording of `jdk.ObjectAllocationSample` only, made to measure how the event's
`weight` attributes bytes to stacks *within one thread* when allocation sizes interleave (the
limit of D6 W2 in `doc/plans/sample-weights.md`). Read by `JfrCompareTest`.

Made on 2026-12-12, Linux x86_64, Ubuntu OpenJDK 21.0.12 (`21.0.12.1+1-1-24.04.4`), from an empty
directory with `JAVA_TOOL_OPTIONS` unset, with the same [`alloc.jfc`](alloc.jfc) as above. `jfr
summary` lists only `jdk.ObjectAllocationSample` (300), `jdk.Checkpoint` and `jdk.Metadata`.

```bash
javac -d classes AllocInterleaved.java
java -Xmx256m -XX:StartFlightRecording=settings=alloc.jfc,filename=jdk-alloc-interleaved.jfr \
     -cp classes AllocInterleaved 2
```

[`AllocInterleaved.java`](AllocInterleaved.java) runs one thread, `mixed`, that alternates
`big()` (one 64 KiB array) and `small()` (344 64-byte arrays) for two seconds, and prints the bytes
each allocated, counting a 16-byte array header. This run printed:

```
big bytes   8899339520
small bytes 3736115200
```

so `big()` allocated 70.43% of the bytes; the ratio is fixed by the loop, so every run has it.

| Leaf (thread `mixed`) | Events | `sum(weight)` |
|---|---|---|
| `AllocInterleaved.big` | 162 (54.00%) | 6,036,691,120 (52.79%) |
| `AllocInterleaved.small` | 136 (45.33%) | 5,379,424,800 (47.04%) |

The other 2 events (threads `main` and `C1 CompilerThread0`) weigh 18,838,088 together. The
thread's weights sum to 90.35% of the bytes the program counted. The same per-leaf numbers come from
`jfr print --json` aggregated by the top frame, and from `JfrCompare`.

Three more runs of the same command, not kept, gave `big()` 53.28%, 71.42% and 63.37% of the
weight (52.67%, 63.82% and 66.67% of the events), against the same 70.43% of the bytes. Within a
thread the weight share of a stack sat 17.6 points below its byte share in the kept run and ranged
from 52.79% to 71.42% over the four, and it was nearer the byte share than the event share in two of
the four runs, not in the other two. The JDK charges the bytes
since the thread's previous sample to the one allocation sampled, so a stack's share depends on
which allocations happen to be sampled. Between threads, the weight share matched the byte share to
0.15 points (`jdk-alloc-sample.jfr`).

| File | Bytes | sha256 |
|---|---|---|
| `jdk-alloc-interleaved.jfr` | 118,117 | `16732804efdb0d5d07ad1003a2e9ddca61d6cb985094a08ab5877ce4c1b75496` |
