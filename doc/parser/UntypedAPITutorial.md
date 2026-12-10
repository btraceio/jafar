# JAFAR Untyped API Tutorial

This tutorial teaches you how to use JAFAR's Untyped API for flexible, dynamic JFR parsing. The Untyped API represents events as `Map<String, Object>`, allowing you to work with any JFR event type without defining interfaces upfront.

## Table of Contents
1. [Quick Start](#quick-start)
2. [When to Use Untyped API](#when-to-use-untyped-api)
3. [Basic Concepts](#basic-concepts)
4. [Accessing Event Fields](#accessing-event-fields)
5. [Working with Complex Types](#working-with-complex-types)
6. [Working with Arrays](#working-with-arrays)
7. [Type Filtering](#type-filtering)
8. [Advanced Techniques](#advanced-techniques)
9. [Performance Considerations](#performance-considerations)
10. [Complete Example](#complete-example)

## Quick Start

Here's the minimal code to parse JFR events with the Untyped API:

```java
import io.jafar.parser.api.*;
import java.nio.file.Paths;

try (UntypedJafarParser parser = JafarParser.newUntypedParser(Paths.get("recording.jfr"))) {
    parser.handle((type, value, ctl) -> {
        if ("jdk.ExecutionSample".equals(type.getName())) {
            Object state = Values.get(value, "state");
            System.out.println("Thread state: " + state);
        }
    });
    parser.run();
}
```

That's it! The handler receives every event as a Map, and you check the type name to process specific events.

## When to Use Untyped API

**Use the Untyped API when:**
- You don't know event types at compile time
- You're exploring unknown JFR recordings
- You need maximum flexibility
- You're building generic tools (like JFR Shell)
- You want to avoid defining many interfaces

**Use the Typed API when:**
- You know event types upfront
- You want compile-time safety
- You need better IDE support
- You prefer type-safe code

## Basic Concepts

### Event Maps

Every event is represented as `Map<String, Object>` where:
- Keys are field names (e.g., `"state"`, `"duration"`, `"eventThread"`)
- Values can be:
  - Primitive wrappers: `Long` for JFR `int` and `long`, `Short`, `Character`, `Byte`,
    `Boolean`, `Float`, `Double`
  - `String`
  - `Long` epoch nanoseconds for `@Timestamp(TICKS)` fields and `Long` nanoseconds for
    `@Timespan(TICKS)` fields (converted from ticks using the chunk's frequency)
  - `Map<String, Object>` for nested complex types
  - `ComplexType` for constant-pool references
  - `ArrayType` for array fields
  - `null` for absent optional fields

### Type Information

The `type` parameter provides metadata about the event:
- `getName()` - fully-qualified type name (e.g., `"jdk.ExecutionSample"`)
- Use this to filter and dispatch to appropriate handlers

### Values Helper

The `Values` utility class provides safe field access:
- `Values.get(map, "field")` - get a field value
- `Values.get(map, "nested", "field")` - navigate nested structures
- `Values.get(map, "array", 0)` - access array elements
- `Values.as(map, Class, "field")` - get typed value with Optional
- Handles null values gracefully
- `Values.resolvedDeep(map)` - copy with every wrapper unwrapped; a reference to a JFR simple type
  (e.g. `jdk.types.ThreadState`) stays a one-entry map such as `{name=STATE_RUNNABLE}`
- `Values.resolvedDeepCollapsed(map)` - the same, but simple-type references become their value
  (`STATE_RUNNABLE`), as in the typed API. A genuine one-field struct keeps its map. Decided by the
  recording's metadata via `ComplexType.isSimpleType()`

`UntypedStrategy` is accepted by `newUntypedParser(path, strategy)` and every strategy yields the
same events (see the `UntypedStrategy` Javadoc). Runtime bytecode generation is disabled
automatically inside GraalVM `native-image` JVMs (both image build and native runtime), or
explicitly with `-Djafar.codegen=false` (both typed and untyped parsers) or
`-Djafar.untyped.generated=false` (untyped parser only), falling back to the generic `EventStream`
reader without loading `parser-codegen`.

## Accessing Event Fields

### Simple Fields

Access top-level fields directly:

```java
parser.handle((type, value, ctl) -> {
    if ("jdk.FileRead".equals(type.getName())) {
        // Direct map access
        String path = (String) value.get("path");
        Long bytes = (Long) value.get("bytesRead");

        // Or use Values helper (null-safe)
        Object pathObj = Values.get(value, "path");
        Object bytesObj = Values.get(value, "bytes");

        System.out.printf("Read %d bytes from %s%n", bytes, path);
    }
});
```

### Typed Access with Optional

Use `Values.as()` for type-safe access with Optional:

```java
parser.handle((type, value, ctl) -> {
    if ("jdk.FileRead".equals(type.getName())) {
        // Type-safe access
        String path = Values.as(value, String.class, "path").orElse("unknown");
        long bytes = Values.as(value, Long.class, "bytesRead").orElse(0L);

        System.out.printf("Read %d bytes from %s%n", bytes, path);
    }
});
```

### Nested Fields

Navigate nested structures using path notation:

```java
parser.handle((type, value, ctl) -> {
    if ("jdk.ExecutionSample".equals(type.getName())) {
        // Access nested field: eventThread.javaName
        Object threadName = Values.get(value, "eventThread", "javaName");

        // Or with type safety
        String name = Values.as(value, String.class, "eventThread", "javaName")
                           .orElse("unknown");

        System.out.println("Thread: " + name);
    }
});
```

### Deep Nesting

Access deeply nested fields:

```java
parser.handle((type, value, ctl) -> {
    if ("jdk.ExecutionSample".equals(type.getName())) {
        // Access: stackTrace.frames[0].method.type.name
        Object className = Values.get(value, "stackTrace", "frames", 0,
                                     "method", "type", "name", "string");

        if (className != null) {
            System.out.println("Top frame: " + className);
        }
    }
});
```

## Working with Complex Types

### Inline Complex Types

Some complex fields appear directly as nested maps:

```java
parser.handle((type, value, ctl) -> {
    if ("jdk.ExecutionSample".equals(type.getName())) {
        // Get nested map
        Object threadObj = Values.get(value, "eventThread");

        if (threadObj instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> thread = (Map<String, Object>) threadObj;

            String name = (String) thread.get("javaName");
            Long id = (Long) thread.get("javaThreadId");

            System.out.printf("Thread: %s (ID: %d)%n", name, id);
        }
    }
});
```

### ComplexType Wrapper

Constant-pool backed references use `ComplexType` wrapper:

```java
import io.jafar.parser.api.ComplexType;

parser.handle((type, value, ctl) -> {
    if ("jdk.ExecutionSample".equals(type.getName())) {
        Object threadObj = Values.get(value, "eventThread");

        if (threadObj instanceof ComplexType) {
            // Resolve constant-pool reference
            Map<String, Object> thread = ((ComplexType) threadObj).getValue();

            String name = (String) thread.get("javaName");
            System.out.println("Thread: " + name);
        } else if (threadObj instanceof Map) {
            // Inline value
            @SuppressWarnings("unchecked")
            Map<String, Object> thread = (Map<String, Object>) threadObj;
            String name = (String) thread.get("javaName");
            System.out.println("Thread: " + name);
        }
    }
});
```

### Unified Complex Type Access

Use `Values.as()` to handle both cases automatically:

```java
parser.handle((type, value, ctl) -> {
    if ("jdk.ExecutionSample".equals(type.getName())) {
        // Automatically resolves ComplexType or Map
        Optional<Map<String, Object>> threadOpt =
            Values.as(value, Map.class, "eventThread");

        threadOpt.ifPresent(thread -> {
            String name = (String) thread.get("javaName");
            Long id = (Long) thread.get("javaThreadId");
            System.out.printf("Thread: %s (ID: %d)%n", name, id);
        });
    }
});
```

## Working with Arrays

### ArrayType Wrapper

Array fields use the `ArrayType` wrapper. You see the wrapper when you read the field from its map
directly; `Values.get` unwraps it and returns the backing Java array (see
[Iterating Arrays](#iterating-arrays)):

```java
import io.jafar.parser.api.ArrayType;

parser.handle((type, value, ctl) -> {
    if ("jdk.ExecutionSample".equals(type.getName())) {
        Object stackTrace = Values.get(value, "stackTrace"); // a Map
        Object framesObj =
            stackTrace instanceof Map ? ((Map<?, ?>) stackTrace).get("frames") : null;

        if (framesObj instanceof ArrayType) {
            ArrayType arrayType = (ArrayType) framesObj;

            // Get array class
            Class<?> arrayClass = arrayType.getType();
            System.out.println("Array type: " + arrayClass);

            // Get backing array
            Object array = arrayType.getArray();

            if (array instanceof Object[]) {
                Object[] frames = (Object[]) array;
                System.out.println("Stack depth: " + frames.length);
            }
        }
    }
});
```

### Direct Array Element Access

Use `Values.get()` with index to access array elements:

```java
parser.handle((type, value, ctl) -> {
    if ("jdk.ExecutionSample".equals(type.getName())) {
        // Access first frame directly: stackTrace.frames[0]
        Object topFrame = Values.get(value, "stackTrace", "frames", 0);

        if (topFrame != null) {
            // topFrame is a Map or ComplexType
            Object methodName = Values.get((Map<String, Object>) topFrame,
                                         "method", "name", "string");
            System.out.println("Top method: " + methodName);
        }
    }
});
```

### Iterating Arrays

Process all array elements:

```java
parser.handle((type, value, ctl) -> {
    if ("jdk.ExecutionSample".equals(type.getName())) {
        // Values.get returns the backing array, not the ArrayType wrapper
        Object array = Values.get(value, "stackTrace", "frames");

        if (array instanceof Object[]) {
            Object[] frames = (Object[]) array;

            for (Object frameObj : frames) {
                if (frameObj instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> frame = (Map<String, Object>) frameObj;

                    Object methodName = Values.get(frame, "method", "name", "string");
                    System.out.println("  Method: " + methodName);
                } else if (frameObj instanceof ComplexType) {
                    // getValue() is null when the reference points at no constant-pool entry
                    Map<String, Object> frame = ((ComplexType) frameObj).getValue();
                    if (frame != null) {
                        Object methodName = Values.get(frame, "method", "name", "string");
                        System.out.println("  Method: " + methodName);
                    }
                }
            }
        }
    }
});
```

### Primitive Arrays

Handle primitive array types:

```java
parser.handle((type, value, ctl) -> {
    // Values.get returns the backing array, not the ArrayType wrapper
    Object array = Values.get(value, "someField");

    if (array instanceof long[]) {
        // JFR 'int' and 'long' arrays both decode to long[]
        long[] longs = (long[]) array;
        for (long l : longs) {
            System.out.println("Value: " + l);
        }
    } else if (array instanceof byte[]) {
        byte[] bytes = (byte[]) array;
        System.out.println("Byte array length: " + bytes.length);
    }
});
```

The backing array type for each JFR element type:

| JFR element type | `getArray()` returns |
|---|---|
| `int`, `long` | `long[]` |
| `short` | `short[]` |
| `char` | `char[]` |
| `byte` | `byte[]` |
| `boolean` | `boolean[]` |
| `float` | `float[]` |
| `double` | `double[]` |
| `java.lang.String`, complex and constant-pool types | `Object[]` |

`int` arrays are `long[]` for the same reason scalar `int` fields are `Long`: the untyped API
represents every JFR `int` as a `long`. `@Timestamp(TICKS)` and `@Timespan(TICKS)` elements are
converted to epoch nanoseconds and nanosecond durations, which do not fit in an `int`.

## Type Filtering

### Filtering Before Decoding

Give the parser a type filter and it skips every other event without decoding it:

```java
parser.handle(
    TypeFilter.named("jdk.FileRead"),
    (type, value, ctl) -> {
        Object path = Values.get(value, "path");
        System.out.println("File read: " + path);
    });
```

This is the fast way to read a few event types out of a large recording. A handler registered
without a filter (the forms below) makes the parser decode every event, whatever other handlers
are registered.

- The filter is asked once per chunk and event type, not once per event. It runs on the chunk's
  thread, so it must be thread-safe and must give the same answer for the same type every time.
- An event that is not decoded cannot fail to decode. A corrupted event of a type no handler wants
  is not reported to `onDecodeError` and does not fail the parse.
- The handler is called once per event even if you register it twice, with or without a filter.

### Skipping Chunks by Start Time

When you only want events from some point in time on, say so, and the parser skips whole chunks:

```java
TimeRange lastMinute = TimeRange.since(endNanos - 60_000_000_000L);
parser.handle(
    TypeFilter.named("jdk.ExecutionSample"),
    lastMinute,
    (type, value, ctl) -> {
        long startTime = (Long) value.get("startTime");
        if (startTime >= lastMinute.fromEpochNanos()) {
            // ...
        }
    });
```

- **The range is a hint, not a filter.** From the chunks that are read, the handler gets every
  event of the accepted types, so it must still check `startTime`. No event that starts in the
  range is withheld.
- **Only the lower bound skips chunks.** A chunk that ends before the range begins is skipped. A
  chunk that starts after the range ends is not: an event is written when it is committed and can
  start long before its chunk. `TimeRange.until(t)` is accepted and skips nothing.
- A chunk that was never finished is always read, and a handler registered without a range keeps
  every chunk.
- Times are epoch nanoseconds, the unit of an event's `startTime`.

### Single Type Handler

Checking the type inside the handler also works, but every event has been decoded by then:

```java
parser.handle((type, value, ctl) -> {
    if ("jdk.FileRead".equals(type.getName())) {
        Object path = Values.get(value, "path");
        System.out.println("File read: " + path);
    }
});
```

### Multiple Type Handler

Handle multiple event types in one handler:

```java
parser.handle((type, value, ctl) -> {
    String typeName = type.getName();

    switch (typeName) {
        case "jdk.FileRead":
            Object path = Values.get(value, "path");
            System.out.println("File read: " + path);
            break;

        case "jdk.FileWrite":
            Object writePath = Values.get(value, "path");
            System.out.println("File write: " + writePath);
            break;

        case "jdk.SocketRead":
            Object address = Values.get(value, "address");
            System.out.println("Socket read: " + address);
            break;
    }
});
```

### Pattern-Based Filtering

Filter by type name patterns:

```java
parser.handle((type, value, ctl) -> {
    String typeName = type.getName();

    // All JDK events
    if (typeName.startsWith("jdk.")) {
        // Process JDK event
    }

    // All GC events
    if (typeName.startsWith("jdk.") && typeName.contains("GC")) {
        System.out.println("GC event: " + typeName);
    }

    // All Datadog profiler events
    if (typeName.startsWith("datadog.")) {
        // Process Datadog event
    }
});
```

### Counting Event Types

Count the events of every type without decoding any of them:

```java
SortedMap<String, Long> counts = parser.countEvents(); // runs the parse
counts.forEach((name, count) -> System.out.printf("%8d %s%n", count, name));
```

`countEvents(TypeFilter)` counts only the types the filter accepts. Both read each event's header
and skip its payload, `startTime` included: on the 124.8 MB, 32-chunk recording of
`QueryPushdownBenchmark`, counting took 91 ms this way and 451-477 ms by decoding every event in a
handler (JDK 21, 4 processors).

For more than the count, register a header handler. It receives the event's type, its size in
bytes and its `startTime`, still without the event being decoded:

```java
Map<String, LongAdder> bytes = new ConcurrentHashMap<>();
parser.handleHeaders(
    type -> true,
    (type, size, startTime, ctl) ->
        bytes.computeIfAbsent(type.getName(), k -> new LongAdder()).add(size));
parser.run();
```

`startTime` is the value a decoded event carries under `"startTime"` (epoch nanoseconds for every
JDK event), or `UntypedJafarParser.EventHeaderHandler.NO_START_TIME` for a type without a `long startTime` field. The
fields before it are skipped, not decoded. A header handler and a value handler can share a parse:
an event a value handler wants is decoded for it, after the header handler has run. The Go parser
offers the same as `Options.OnEventHeader` and `Parser.CountEvents`.

## Advanced Techniques

### String Extraction Helper

Handle different string representations:

```java
private static String extractString(Object value) {
    if (value == null) return "";
    if (value instanceof ComplexType) {
        Map<String, Object> map = ((ComplexType) value).getValue();
        Object str = map.get("string");
        return str != null ? String.valueOf(str) : "";
    }
    if (value instanceof String) return (String) value;
    return String.valueOf(value);
}

// Usage
parser.handle((type, value, ctl) -> {
    if ("jdk.ExecutionSample".equals(type.getName())) {
        Object stateObj = Values.get(value, "state", "name");
        String state = extractString(stateObj);
        System.out.println("State: " + state);
    }
});
```

### Field Existence Checking

Check if a field exists before accessing:

```java
parser.handle((type, value, ctl) -> {
    if ("jdk.FileRead".equals(type.getName())) {
        // Check if field exists
        if (value.containsKey("bytesRead")) {
            Object bytes = value.get("bytesRead");
            System.out.println("Bytes: " + bytes);
        } else if (value.containsKey("bytes")) {
            Object bytes = value.get("bytes");
            System.out.println("Bytes: " + bytes);
        }
    }
});
```

### Reusing Parsing Context

Share context across multiple parses:

```java
ParsingContext ctx = ParsingContext.create();

// Parse first recording
try (UntypedJafarParser parser = ctx.newUntypedParser(Paths.get("recording1.jfr"))) {
    parser.handle((type, value, ctl) -> {
        // Process events
    });
    parser.run();
}

// Parse second recording
try (UntypedJafarParser parser = ctx.newUntypedParser(Paths.get("recording2.jfr"))) {
    parser.handle((type, value, ctl) -> {
        // Process events
    });
    parser.run();
}

System.out.println("Total uptime: " + ctx.uptime() + "ns");
```

Parsers made from the same context reuse each other's generated event deserializers: the second
parse of a recording, or of another recording written by the same JVM build and agents, generates
none. Recordings from different producers usually share nothing, because the cache key includes
the type ids the producer assigned. `UntypedJafarParser.open(path)` takes no context and reuses
nothing between parses.

### Early Termination

Stop parsing when done:

```java
AtomicInteger count = new AtomicInteger(0);

parser.handle((type, value, ctl) -> {
    if ("jdk.ExecutionSample".equals(type.getName())) {
        if (count.incrementAndGet() >= 1000) {
            ctl.abort();  // Stop after 1000 samples
        }
    }
});
```

`abort()` stops the whole parse, not only the current chunk, and the handlers not yet called for
that event are skipped. Chunks are parsed in parallel, so `count` can end slightly above 1000 -
at most one extra event per other parsing thread - so cap on your own count if you need an exact
number.

### Reading Durations and Timestamps

`@Timespan(TICKS)` and `@Timestamp(TICKS)` fields are already converted: the map holds nanoseconds
and epoch nanoseconds. Do not convert them again:

```java
parser.handle((type, value, ctl) -> {
    if ("jdk.FileRead".equals(type.getName())) {
        Object durationObj = Values.get(value, "duration");

        if (durationObj instanceof Number) {
            long nanos = ((Number) durationObj).longValue();
            double ms = nanos / 1_000_000.0;

            System.out.printf("Duration: %.2f ms%n", ms);
        }
    }
});
```

### Undecodable Events

If an event's payload cannot be decoded (a corrupted or non-conforming recording), `run()` fails
by default with an `IOException`. Its cause chain contains an
`io.jafar.parser.api.EventDecodingException` whose message names the event type, the chunk and the
event's position in it, for example
`Cannot decode event of type jdk.ExecutionSample (id 101) in chunk 1 at position 271 (size 29)`.
The same details are available from `getTypeName()`, `getTypeId()`, `getChunkIndex()`,
`getPosition()` and `getSize()`, and `getCause()` is the decoder's reason.

Event handlers never receive the bad event, not even partially. Events decoded before the failure
have already been delivered. Chunks are parsed in parallel, so events from other chunks may have
been delivered too.

```java
try (UntypedJafarParser p = JafarParser.newUntypedParser(path)) {
    p.handle((type, value, ctl) -> { /* ... */ });
    p.run();
} catch (IOException e) {
    for (Throwable c = e; c != null; c = c.getCause()) {
        System.err.println(c);  // includes "Cannot decode event of type ..."
    }
}
```

To read such a recording on a best-effort basis instead, register a decode error handler. Return
`true` to skip the event and continue with the next one, `false` to fail the parse. If the handler
throws, the parse fails with that exception. It is called from the threads parsing the chunks, so
it must be thread-safe:

```java
AtomicLong skipped = new AtomicLong();
try (UntypedJafarParser p = JafarParser.newUntypedParser(path)) {
    p.handle((type, value, ctl) -> { /* ... */ });
    p.onDecodeError(failure -> {
        System.err.println("skipped: " + failure.getMessage());
        return skipped.incrementAndGet() <= 100;  // give up after 100 bad events
    });
    p.run();
}
```

Skipping recovers cleanly from a bad event *payload*: parsing resumes at the next event, located by
the size the chunk declares for each event. A reference to a pooled string that does not exist is
such a payload error too; it is never read as `null`.

A corrupted *constant pool* entry is different, and always fails the parse, even with a decode error
handler. Pool entries are not length-prefixed, so past an entry that cannot be read the rest of the
checkpoint cannot be located, and no later reference in the chunk could be trusted. The
`IOException` names the pool and the entry, for example
`Constant pool java.lang.String, index 19: Unexpected string constant id: 127`. A pool whose type
the chunk metadata does not declare fails the same way, since its entries cannot be skipped either:
`Constant pool of type 77 (1 entries): the type is not declared in the chunk metadata`. So an event
handler never sees a partially indexed pool.

A reference that does not resolve in an intact chunk reads as `null` for every pooled field except
a string, as in the JDK's own reader. That includes the indices writers use for an absent value: 0,
which HotSpot writes (an event recorded without a stack trace, for example), and `Long.MIN_VALUE`,
which the JMC writer (`org.openjdk.jmc.flightrecorder.writer`, used by dd-trace-java) writes for a
null value. A pool entry that cannot be decoded when it is resolved, such as one whose string field
refers to a string entry that does not exist, makes `getValue()` (and so `Values.get` and
`Values.resolvedDeep`) throw, the same exception every time.

> The Go parser offers the same choice through `Options.OnError`. There, ignoring the error is the
> default; in Java, failing is. A corrupted constant pool entry is also reported through `OnError`
> there: the entries indexed before it stay usable, and references to the rest are reported one by
> one. See [go-parser/README.md](../../go-parser/README.md#error-handling).

## Performance Considerations

### 1. Avoid Unnecessary String Checks

Cache type name checks:

```java
// Inefficient
parser.handle((type, value, ctl) -> {
    if ("jdk.FileRead".equals(type.getName())) { }
    if ("jdk.FileWrite".equals(type.getName())) { }
    if ("jdk.SocketRead".equals(type.getName())) { }
});

// Better - single getName() call
parser.handle((type, value, ctl) -> {
    String typeName = type.getName();
    if ("jdk.FileRead".equals(typeName)) { }
    else if ("jdk.FileWrite".equals(typeName)) { }
    else if ("jdk.SocketRead".equals(typeName)) { }
});
```

### 2. Minimize Map Lookups

Cache frequently accessed fields:

```java
parser.handle((type, value, ctl) -> {
    if ("jdk.ExecutionSample".equals(type.getName())) {
        // Cache thread object
        Object threadObj = Values.get(value, "eventThread");

        if (threadObj instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> thread = (Map<String, Object>) threadObj;

            // Reuse thread map for multiple field accesses
            String name = (String) thread.get("javaName");
            Long id = (Long) thread.get("javaThreadId");
            String osName = (String) thread.get("osName");
        }
    }
});
```

### 3. Use Direct Map Access for Known Fields

Skip `Values.get()` when you know the structure:

```java
// Slower
Object bytes = Values.get(value, "bytes");

// Faster for known structure
Object bytes = value.get("bytes");
```

### 4. Use Thread-Safe Collections

The parser processes chunks in parallel, so use concurrent collections:

```java
// Good - thread-safe collections
Map<String, AtomicLong> fileStats = new ConcurrentHashMap<>();

parser.handle((type, value, ctl) -> {
    if ("jdk.FileRead".equals(type.getName())) {
        String path = (String) value.get("path");
        Long bytes = (Long) value.get("bytesRead");

        if (path != null && bytes != null) {
            fileStats.computeIfAbsent(path, k -> new AtomicLong())
                    .addAndGet(bytes);
        }
    }
});

// Bad - manual threading adds unnecessary overhead
```

The parser already parallelizes chunk processing across available cores, so handlers execute concurrently. Use `ConcurrentHashMap`, `AtomicLong`, and other concurrent collections instead of manual synchronization.

### 5. Filter Early

Best: register the handler with a type filter, so unwanted events are never decoded (see
[Filtering Before Decoding](#filtering-before-decoding)). On a generated 125 MB recording,
reading a type that makes up 0.01% of the events took 71 ms with a filter and 583 ms without.

When the decision needs more than the type, reject as early as you can inside the handler:

```java
parser.handle((type, value, ctl) -> {
    String typeName = type.getName();

    // Quick rejection
    if (!typeName.startsWith("jdk.")) {
        return;
    }

    // Process only relevant events
    if (typeName.equals("jdk.FileRead")) {
        // Process
    }
});
```

## Complete Example

Here's a comprehensive example analyzing I/O operations:

```java
package com.example;

import io.jafar.parser.api.*;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

public class IOAnalyzer {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: IOAnalyzer <recording.jfr>");
            System.exit(1);
        }

        Path jfrFile = Paths.get(args[0]);

        // Statistics
        Map<String, AtomicLong> fileReadCounts = new HashMap<>();
        Map<String, AtomicLong> fileReadBytes = new HashMap<>();
        Map<String, AtomicLong> socketReadCounts = new HashMap<>();
        AtomicLong totalFileReads = new AtomicLong(0);
        AtomicLong totalSocketReads = new AtomicLong(0);

        // Parse recording
        ParsingContext ctx = ParsingContext.create();
        try (UntypedJafarParser parser = ctx.newUntypedParser(jfrFile)) {
            parser.handle((type, value, ctl) -> {
                String typeName = type.getName();

                if ("jdk.FileRead".equals(typeName)) {
                    totalFileReads.incrementAndGet();

                    // Extract path
                    String path = Values.as(value, String.class, "path")
                                       .orElse("unknown");

                    // Extract bytes
                    long bytes = Values.as(value, Long.class, "bytesRead")
                                      .orElse(0L);

                    // Count by file
                    fileReadCounts.computeIfAbsent(path, k -> new AtomicLong())
                                 .incrementAndGet();
                    fileReadBytes.computeIfAbsent(path, k -> new AtomicLong())
                                .addAndGet(bytes);

                } else if ("jdk.SocketRead".equals(typeName)) {
                    totalSocketReads.incrementAndGet();

                    // Extract address and port
                    String address = Values.as(value, String.class, "address")
                                          .orElse("unknown");
                    // JFR int fields surface as Long in the untyped API
                    Long port = Values.as(value, Long.class, "port")
                                     .orElse(0L);

                    String endpoint = address + ":" + port;

                    socketReadCounts.computeIfAbsent(endpoint, k -> new AtomicLong())
                                   .incrementAndGet();
                }
            });

            parser.run();
        }

        // Display results
        System.out.println("=".repeat(80));
        System.out.println("I/O Analysis");
        System.out.println("=".repeat(80));
        System.out.printf("Total file reads: %,d%n", totalFileReads.get());
        System.out.printf("Total socket reads: %,d%n", totalSocketReads.get());
        System.out.printf("Parser uptime: %,d ms%n%n", ctx.uptime() / 1_000_000);

        if (!fileReadCounts.isEmpty()) {
            System.out.println("Top 10 files by read count:");
            fileReadCounts.entrySet().stream()
                .sorted(Map.Entry.<String, AtomicLong>comparingByValue((a, b) ->
                    Long.compare(b.get(), a.get())))
                .limit(10)
                .forEach(e -> {
                    long count = e.getValue().get();
                    long bytes = fileReadBytes.getOrDefault(e.getKey(),
                        new AtomicLong(0)).get();
                    System.out.printf("  %6d reads (%s): %s%n",
                        count, formatBytes(bytes), e.getKey());
                });
        }

        if (!socketReadCounts.isEmpty()) {
            System.out.println("\nTop 10 socket endpoints by read count:");
            socketReadCounts.entrySet().stream()
                .sorted(Map.Entry.<String, AtomicLong>comparingByValue((a, b) ->
                    Long.compare(b.get(), a.get())))
                .limit(10)
                .forEach(e -> System.out.printf("  %6d reads: %s%n",
                    e.getValue().get(), e.getKey()));
        }
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024)
            return String.format("%.2f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024)
            return String.format("%.2f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }
}
```

## Next Steps

- Learn about the [Typed API](TypedAPITutorial.md) for type-safe parsing
- Explore [JFR Shell](../cli/Tutorial.md) for interactive analysis
- Check [Performance Report](../performance/PerformanceReport.md) for optimization tips

## Related Documentation

- [README.md](../README.md) - Project overview and quick start
- [Values API](../parser-core/src/main/java/io/jafar/parser/api/Values.java) - Field access utilities
