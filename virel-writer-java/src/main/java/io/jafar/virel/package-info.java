/**
 * A writer for VIREL recordings: native chunks ({@code .virl}) and containers ({@code .virc}).
 *
 * <p>{@link io.jafar.virel.VirelWriter} writes chunks to a {@link io.jafar.virel.VirelSink}: a
 * file, an output stream, memory, or a {@link io.jafar.virel.ContainerSink} around any of them. The
 * format is specified in {@code doc/TraceContainerFormat.md} of https://github.com/btraceio/virel;
 * Jafar's parsers read the output.
 */
package io.jafar.virel;
