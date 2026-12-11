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
