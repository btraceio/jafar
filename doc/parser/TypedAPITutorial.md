# JAFAR Typed API Tutorial

This tutorial teaches you how to use JAFAR's Typed API for type-safe, high-performance JFR parsing. The Typed API uses Java interfaces annotated with `@JfrType` to represent JFR events, providing compile-time safety and excellent IDE support.

## Table of Contents
1. [Quick Start](#quick-start)
2. [Basic Concepts](#basic-concepts)
3. [Defining Event Interfaces](#defining-event-interfaces)
4. [Parsing Events](#parsing-events)
5. [Working with Complex Types](#working-with-complex-types)
6. [Advanced Features](#advanced-features)
7. [Performance Tips](#performance-tips)
8. [Complete Example](#complete-example)

## Quick Start

Here's the minimal code to parse JFR events with the Typed API:

```java
import io.jafar.parser.api.*;
import java.nio.file.Paths;

// 1. Define an interface for the event type
@JfrType("jdk.ExecutionSample")
public interface ExecutionSample {
    @JfrField("state")
    String state();
}

// 2. Create parser and register handler
try (TypedJafarParser parser = JafarParser.newTypedParser(Paths.get("recording.jfr"))) {
    parser.handle(ExecutionSample.class, (event, ctl) -> {
        System.out.println("Thread state: " + event.state());
    });
    parser.run();
}
```

That's it! The parser will invoke your handler for every `jdk.ExecutionSample` event.

## Basic Concepts

### Event Interfaces

Event interfaces are plain Java interfaces that represent JFR event types. They:
- Must be annotated with `@JfrType("event.type.name")`
- Contain zero-argument methods that return event field values
- Can represent both JDK events and custom application events
- Are implemented at runtime using bytecode generation

### Handlers

Handlers are lambda functions or method references that:
- Receive event instances and a control object
- Execute on the chunk parsing threads, concurrently for different chunks, so they must be
  thread-safe (or use `ParsingContext.create().withParallelism(1)` for sequential, file-ordered calls)
- Should be fast (offload heavy work to background threads)
- Can abort parsing early using `ctl.abort()`

### Control Object

The `Control` parameter provides:
- `stream().position()` - current byte offset in the JFR file
- `abort()` - stop the whole parse (every chunk) without throwing an exception. Chunks are parsed
  in parallel: the calling thread gets no further event, and each other chunk thread finishes at
  most the one event it was already dispatching. See the `Control.abort()` Javadoc.
- `chunkInfo()` - chunk metadata (start time, duration, tick conversion)

## Defining Event Interfaces

### Simple Fields

Map JFR fields to Java methods with matching types:

```java
@JfrType("jdk.FileRead")
public interface FileRead {
    String path();           // String field
    long bytes();           // long field
    long duration();        // nanoseconds (ticks)
    Instant startTime();    // timestamp
}
```

### Field Name Mapping

Use `@JfrField` when Java method names differ from JFR field names:

```java
@JfrType("jdk.SocketRead")
public interface SocketRead {
    @JfrField("address")
    String hostAddress();   // JFR field "address" → method "hostAddress()"

    int port();            // Exact match, no annotation needed
    long bytesRead();      // Exact match
}
```

### Adding Helper Methods

Use `@JfrIgnore` to add custom methods that aren't bound to JFR fields:

```java
@JfrType("jdk.ExecutionSample")
public interface ExecutionSample {
    String state();
    JFRJdkTypesStackTrace stackTrace();

    @JfrIgnore
    default boolean isRunnable() {
        return "STATE_RUNNABLE".equals(state());  // Helper method, not a JFR field
    }

    @JfrIgnore
    default int stackDepth() {
        JFRJdkTypesStackTrace stack = stackTrace();
        return stack != null && stack.frames() != null ? stack.frames().length : 0;
    }
}
```

A default method is the interface's own code: neither the runtime generator nor `jafar-processor`
binds it to a JFR field, even when its name matches one, so it always runs as written. `@JfrIgnore`
on it is optional and marks it as a helper. On an abstract method, `@JfrIgnore` keeps it from being
bound to a field: the generated class returns `0`, `false` or `null` for it.

**Note**: To skip deserializing fields you don't need, simply don't declare them in the interface. The parser automatically skips fields that aren't declared.

### Raw Field Access

Request raw constant pool index instead of deserialized complex type:

```java
@JfrType("jdk.ExecutionSample")
public interface ExecutionSample {
    @JfrField(value = "eventThread", raw = true)
    long eventThreadIndex();  // Returns CP index instead of Thread object

    JFRJavaLangThread eventThread();  // Normal deserialized complex type
}

@JfrType("jdk.types.StackFrame")
public interface StackFrame {
    @JfrField(value = "method", raw = true)
    long methodIndex();  // Returns CP index for method

    JFRJdkTypesMethod method();  // Normal deserialized method object
}
```

Raw access is useful when:
- You need to track object identity by CP index
- You want to avoid deserialization overhead for complex types
- You're building custom constant pool analysis tools

### Generating the Interface From Your Event Class

If you write the events yourself as `jdk.jfr.Event` subclasses, the build-time processor can write
the `@JfrType` interface for you, so the fields are declared once. Annotate the class
`@GenerateJfrType`:

```java
package com.example;

import io.jafar.parser.api.GenerateJfrType;
import jdk.jfr.Label;
import jdk.jfr.Name;

@GenerateJfrType
@Name("com.example.Request")
public class RequestEvent extends jdk.jfr.Event {
    @Label("Request ID") String requestId;
    long bytes;
}
```

Compiling it with `jafar-processor` on the processor path generates `com.example.RequestEventJfr`
(`startTime()`, `duration()`, `eventThread()`, `requestId()`, `bytes()`), a `JfrThread` interface
for `eventThread()`, and their handlers. This program records three events and reads them back
through the generated interface:

```java
package com.example;

import io.jafar.parser.api.JafarParser;
import io.jafar.parser.api.TypedJafarParser;
import java.nio.file.Path;
import jdk.jfr.Recording;

public class Main {
    public static void main(String[] args) throws Exception {
        Path jfr = Path.of("request.jfr");
        try (Recording r = new Recording()) {
            r.enable(RequestEvent.class);
            r.start();
            for (int i = 0; i < 3; i++) {
                RequestEvent e = new RequestEvent();
                e.requestId = "req-" + i;
                e.bytes = 100L * i;
                e.commit();
            }
            r.stop();
            r.dump(jfr);
        }
        try (TypedJafarParser parser = JafarParser.newTypedParser(jfr)) {
            parser.handle(RequestEventJfr.class, (e, ctl) -> System.out.println(e.requestId() + " " + e.bytes()));
            parser.run();
        }
    }
}
```

`@GenerateJfrType` is not in release 0.29.0 or earlier, and `jafar-processor` is not published, so
build both from this repository:

```bash
./gradlew :parser-core:publishToMavenLocal :parser-codegen:publishToMavenLocal \
          :parser:publishToMavenLocal :jafar-processor:jar
```

Then, in your project's `build.gradle` (`<version>` is the repository's version, e.g.
`0.31.0-SNAPSHOT`, as in the jar's file name):

```gradle
plugins { id 'application' }
repositories { mavenLocal(); mavenCentral() }
dependencies {
    implementation 'io.btrace:jafar-parser:<version>'
    annotationProcessor 'io.btrace:jafar-parser:<version>'
    annotationProcessor files('/path/to/jafar/jafar-processor/build/libs/jafar-processor-<version>.jar')
}
application { mainClass = 'com.example.Main' }
```

`gradle run` prints:

```
Note: Generated ServiceLoader registration for 2 factories
req-0 0
req-1 100
req-2 200
```

With plain `javac`, put `parser-core` on both paths:
`javac -cp parser-core-<version>.jar -processorpath jafar-processor-<version>.jar:parser-core-<version>.jar ...`.
Running then needs `parser-core` and `slf4j-api` on the class path.

Which fields become accessors, how the interface is named, and when the processor refuses a class
are listed under
[Or: Generate the Interface From Your `jdk.jfr.Event` Class](../../README.md#or-generate-the-interface-from-your-jdkjfrevent-class)
in the README.

## Parsing Events

### Basic Parsing

```java
try (TypedJafarParser parser = JafarParser.newTypedParser(Paths.get("recording.jfr"))) {
    HandlerRegistration<FileRead> reg = parser.handle(FileRead.class, (event, ctl) -> {
        System.out.printf("Read %d bytes from %s%n", event.bytes(), event.path());
    });

    parser.run();  // Blocks until parsing completes

    reg.close();  // Deregister (optional: closing the parser deregisters every handler)
}
```

### Multiple Event Types

Register handlers for different event types:

```java
try (TypedJafarParser parser = JafarParser.newTypedParser(Paths.get("recording.jfr"))) {
    // Handler 1: File reads
    parser.handle(FileRead.class, (event, ctl) -> {
        System.out.println("File read: " + event.path());
    });

    // Handler 2: Execution samples
    parser.handle(ExecutionSample.class, (event, ctl) -> {
        System.out.println("State: " + event.state());
    });

    // Handler 3: GC events
    parser.handle(GCHeapSummary.class, (event, ctl) -> {
        System.out.println("Heap used: " + event.heapUsed());
    });

    parser.run();  // All handlers execute as events are parsed
}
```

### One Interface per JFR Type

A parser decodes each JFR type into one interface: the type of every interface passed to `handle`,
and of every interface their accessors return. Events and constant pool entries are decoded once and
shared by all handlers, so several handlers can use the same interface, but two interfaces with the
same `@JfrType` cannot both be used in one parser. The second `handle` call throws an
`IllegalArgumentException` naming the JFR type and both interfaces, and registers nothing:

```java
parser.handle(ExecutionSample.class, (event, ctl) -> {});      // jdk.ExecutionSample
parser.handle(MyExecutionSample.class, (event, ctl) -> {});    // also jdk.ExecutionSample: throws
```

The same applies to referenced types: if `ExecutionSample.eventThread()` returns `JFRJavaLangThread`
and another handled interface returns its own `java.lang.Thread` interface, the second `handle` call
throws. Use one interface per JFR type in a parser, or a separate parser.

Build-time generated factories (see the README) follow the handlers: a factory decodes its type only
when the handlers use the interface it was generated for, and a handler for another interface of
that type gets it decoded at runtime. `parser.ignoreDiscoveredFactories()`, called before any `handle()`, makes a
parser ignore the factories found on the classpath.

Inside GraalVM `native-image` JVMs (both image build and native runtime), or when
`-Djafar.codegen=false` is set, runtime bytecode generation is disabled automatically without
loading `parser-codegen`. Build-time `HandlerFactory` implementations continue to decode their
types normally; handling an event type with no build-time factory fails with `IllegalStateException`
explaining why runtime codegen is disabled.

### Early Termination

Stop parsing when you've collected enough data:

```java
AtomicInteger count = new AtomicInteger(0);

try (TypedJafarParser parser = JafarParser.newTypedParser(Paths.get("recording.jfr"))) {
    parser.handle(ExecutionSample.class, (event, ctl) -> {
        if (count.incrementAndGet() >= 1000) {
            ctl.abort();  // Stop after 1000 samples
        }
    });
    parser.run();
}

System.out.println("Processed " + count.get() + " samples");
```

`abort()` stops every chunk, not just the one the handler is in. Because chunks are parsed in
parallel, `count` can end slightly above 1000 - at most one extra event per other parsing thread -
so cap on your own count if you need an exact number.

### Error Handling

Exceptions thrown from handlers propagate from `run()`:

```java
try (TypedJafarParser parser = JafarParser.newTypedParser(Paths.get("recording.jfr"))) {
    parser.handle(FileRead.class, (event, ctl) -> {
        if (event.bytes() < 0) {
            throw new IllegalStateException("Invalid byte count: " + event.bytes());
        }
    });

    parser.run();
} catch (Exception e) {
    System.err.println("Parsing failed: " + e.getMessage());
}
```

## Working with Complex Types

### Nested Complex Types

JFR events often contain nested structures. Define interfaces for nested types:

```java
@JfrType("java.lang.Thread")
public interface JFRJavaLangThread {
    String javaName();
    long javaThreadId();
    String osName();
}

@JfrType("jdk.ExecutionSample")
public interface ExecutionSample {
    String state();
    JFRJavaLangThread eventThread();  // Nested complex type
}

// Usage
parser.handle(ExecutionSample.class, (event, ctl) -> {
    JFRJavaLangThread thread = event.eventThread();
    if (thread != null) {
        System.out.println("Thread: " + thread.javaName() + " (ID: " + thread.javaThreadId() + ")");
    }
});
```

### Deep Nesting

Access deeply nested fields:

```java
@JfrType("jdk.types.Method")
public interface JFRJdkTypesMethod {
    JFRJavaLangClass type();
    JFRJdkTypesSymbol name();
}

@JfrType("jdk.types.StackFrame")
public interface JFRJdkTypesStackFrame {
    JFRJdkTypesMethod method();
    int lineNumber();
}

@JfrType("jdk.types.StackTrace")
public interface JFRJdkTypesStackTrace {
    JFRJdkTypesStackFrame[] frames();
}

@JfrType("jdk.ExecutionSample")
public interface ExecutionSample {
    JFRJdkTypesStackTrace stackTrace();
}

// Usage
parser.handle(ExecutionSample.class, (event, ctl) -> {
    JFRJdkTypesStackTrace stack = event.stackTrace();
    if (stack != null && stack.frames() != null && stack.frames().length > 0) {
        JFRJdkTypesStackFrame topFrame = stack.frames()[0];
        JFRJdkTypesMethod method = topFrame.method();
        if (method != null && method.type() != null) {
            System.out.println("Top frame: " + method.type().name());
        }
    }
});
```

### Arrays

Handle array fields:

```java
@JfrType("jdk.types.StackTrace")
public interface JFRJdkTypesStackTrace {
    JFRJdkTypesStackFrame[] frames();  // Array of complex types
    boolean truncated();
}

// Usage
parser.handle(ExecutionSample.class, (event, ctl) -> {
    JFRJdkTypesStackTrace stack = event.stackTrace();
    if (stack != null && stack.frames() != null) {
        System.out.println("Stack depth: " + stack.frames().length);
        for (JFRJdkTypesStackFrame frame : stack.frames()) {
            // Process each frame
        }
    }
});
```

## Advanced Features

### Reusing Parsing Context

Reuse a `ParsingContext` across multiple recordings for better performance:

```java
ParsingContext ctx = ParsingContext.create();

// Parse first recording
try (TypedJafarParser parser = ctx.newTypedParser(Paths.get("recording1.jfr"))) {
    parser.handle(ExecutionSample.class, (event, ctl) -> {
        // Process event
    });
    parser.run();
}

// Parse second recording (reuses generated classes)
try (TypedJafarParser parser = ctx.newTypedParser(Paths.get("recording2.jfr"))) {
    parser.handle(ExecutionSample.class, (event, ctl) -> {
        // Process event
    });
    parser.run();
}

System.out.println("Total uptime: " + ctx.uptime() + "ns");
```

### Converting Ticks

Convert JFR tick values to time units:

```java
parser.handle(FileRead.class, (event, ctl) -> {
    long durationNanos = ctl.chunkInfo().asDurationNanos(event.duration());
    double durationMs = durationNanos / 1_000_000.0;
    System.out.printf("Duration: %.2f ms%n", durationMs);
});
```

### Chunk Information

Access chunk metadata:

```java
parser.handle(ExecutionSample.class, (event, ctl) -> {
    ChunkInfo chunk = ctl.chunkInfo();
    System.out.println("Chunk start: " + chunk.startTime());
    System.out.println("Chunk duration: " + chunk.duration());
    System.out.println("Chunk size: " + chunk.size() + " bytes");
    System.out.println("Current position: " + ctl.stream().position());
});
```

### Low-Level Parser Events

Observe parsing lifecycle events:

```java
import io.jafar.parser.internal_api.ChunkParserListener;
import io.jafar.parser.internal_api.metadata.MetadataEvent;

parser.withParserListener(new ChunkParserListener() {
    @Override
    public boolean onMetadata(ParserContext context, MetadataEvent metadata) {
        System.out.println("Metadata event received");
        return true;  // Continue parsing
    }

    @Override
    public boolean onCheckpoint(ParserContext context, CheckpointEvent checkpoint) {
        System.out.println("Checkpoint event received");
        return true;
    }
}).run();
```

## Performance Tips

### 1. Limit Interface to Essential Fields

Only declare methods for fields you actually need:

```java
@JfrType("jdk.ExecutionSample")
public interface ExecutionSample {
    String state();
    JFRJavaLangThread eventThread();
    // Don't declare stackTrace() if you don't need it
    // Parser will skip deserializing unused fields
}
```

Use `@JfrIgnore` to add helper methods without parser binding:

```java
@JfrType("jdk.ExecutionSample")
public interface ExecutionSample {
    String state();
    JFRJavaLangThread eventThread();

    @JfrIgnore
    default boolean isRunnable() {
        return "STATE_RUNNABLE".equals(state());  // Custom logic, not a JFR field
    }
}
```

### 2. Use Raw Access for Complex Types

Skip deserialization of complex types when you only need CP indices:

```java
@JfrType("jdk.ExecutionSample")
public interface ExecutionSample {
    @JfrField(value = "eventThread", raw = true)
    long eventThreadIndex();  // Returns CP index, avoids deserialization
}
```

### 3. Keep Handlers Fast

Keep handler logic simple and fast - the parser already parallelizes chunk processing:

```java
// Good - fast inline processing
Map<String, AtomicLong> stats = new ConcurrentHashMap<>();

parser.handle(FileRead.class, (event, ctl) -> {
    stats.computeIfAbsent(event.path(), k -> new AtomicLong())
         .addAndGet(event.bytes());
});

// Bad - unnecessary overhead
ExecutorService executor = Executors.newFixedThreadPool(4);
parser.handle(FileRead.class, (event, ctl) -> {
    executor.submit(() -> {
        // This adds overhead - parser already uses multiple threads
    });
});
```

The parser processes chunks in parallel across available cores, so handlers execute concurrently. Use thread-safe data structures (like `ConcurrentHashMap`, `AtomicLong`) instead of manual thread management.

### 4. Reuse ParsingContext

Generate event classes once, use many times:

```java
ParsingContext ctx = ParsingContext.create();
for (Path file : jfrFiles) {
    try (TypedJafarParser parser = ctx.newTypedParser(file)) {
        // Parse with shared context
    }
}
```

### 5. Primitive Arrays

Use primitive arrays when possible to avoid boxing:

```java
public interface SomeEvent {
    long[] values();  // long[] is faster than Long[]
}
```

## Complete Example

Here's a complete example that analyzes thread activity from JFR:

```java
package com.example;

import io.jafar.parser.api.*;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

public class ThreadAnalyzer {

    @JfrType("java.lang.Thread")
    public interface JFRJavaLangThread {
        String javaName();
        long javaThreadId();
    }

    @JfrType("jdk.types.Method")
    public interface JFRJdkTypesMethod {
        JFRJavaLangClass type();
    }

    @JfrType("java.lang.Class")
    public interface JFRJavaLangClass {
        String name();
    }

    @JfrType("jdk.types.StackFrame")
    public interface JFRJdkTypesStackFrame {
        JFRJdkTypesMethod method();
    }

    @JfrType("jdk.types.StackTrace")
    public interface JFRJdkTypesStackTrace {
        JFRJdkTypesStackFrame[] frames();
    }

    @JfrType("jdk.ExecutionSample")
    public interface ExecutionSample {
        String state();
        JFRJavaLangThread eventThread();
        JFRJdkTypesStackTrace stackTrace();
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: ThreadAnalyzer <recording.jfr>");
            System.exit(1);
        }

        Path jfrFile = Paths.get(args[0]);

        // Collect statistics
        Map<String, AtomicLong> threadSamples = new HashMap<>();
        Map<String, AtomicLong> methodSamples = new HashMap<>();
        AtomicLong totalSamples = new AtomicLong(0);

        // Parse recording
        ParsingContext ctx = ParsingContext.create();
        try (TypedJafarParser parser = ctx.newTypedParser(jfrFile)) {
            parser.handle(ExecutionSample.class, (event, ctl) -> {
                totalSamples.incrementAndGet();

                // Count by thread
                JFRJavaLangThread thread = event.eventThread();
                if (thread != null && thread.javaName() != null) {
                    threadSamples.computeIfAbsent(thread.javaName(), k -> new AtomicLong())
                                .incrementAndGet();
                }

                // Count by method
                JFRJdkTypesStackTrace stack = event.stackTrace();
                if (stack != null && stack.frames() != null && stack.frames().length > 0) {
                    JFRJdkTypesStackFrame topFrame = stack.frames()[0];
                    JFRJdkTypesMethod method = topFrame.method();
                    if (method != null && method.type() != null) {
                        String className = method.type().name().replace('/', '.');
                        methodSamples.computeIfAbsent(className, k -> new AtomicLong())
                                    .incrementAndGet();
                    }
                }
            });

            parser.run();
        }

        // Display results
        System.out.println("=".repeat(80));
        System.out.println("Thread Activity Analysis");
        System.out.println("=".repeat(80));
        System.out.printf("Total samples: %,d%n", totalSamples.get());
        System.out.printf("Parser uptime: %,d ms%n%n", ctx.uptime() / 1_000_000);

        System.out.println("Top 10 threads by samples:");
        threadSamples.entrySet().stream()
            .sorted(Map.Entry.<String, AtomicLong>comparingByValue((a, b) ->
                Long.compare(b.get(), a.get())))
            .limit(10)
            .forEach(e -> System.out.printf("  %6d samples: %s%n",
                e.getValue().get(), e.getKey()));

        System.out.println("\nTop 10 hot methods:");
        methodSamples.entrySet().stream()
            .sorted(Map.Entry.<String, AtomicLong>comparingByValue((a, b) ->
                Long.compare(b.get(), a.get())))
            .limit(10)
            .forEach(e -> System.out.printf("  %6d samples: %s%n",
                e.getValue().get(), e.getKey()));
    }
}
```

## Next Steps

- Learn about the [Untyped API](UntypedAPITutorial.md) for dynamic event handling
- Explore [JFR Shell](../cli/Tutorial.md) for interactive analysis
- Check [Performance Report](../performance/PerformanceReport.md) for optimization tips

## Related Documentation

- [README.md](../README.md) - Project overview and quick start
- [Gradle Plugin](../README.md#gradle-plugin-generate-jafar-type-interfaces) - Auto-generate event interfaces
