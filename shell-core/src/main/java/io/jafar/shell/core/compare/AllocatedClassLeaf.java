package io.jafar.shell.core.compare;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Decides whether an async-profiler allocation profile ends every stack with the allocated class
 * (decision D6 W3 of the cross-format design; {@code doc/plans/sample-weights.md}), so that a pprof
 * or OTLP reader can drop that frame and leave the allocating method as the leaf, as a JFR
 * allocation event has it.
 *
 * <p>async-profiler adds the class as one more frame above the allocating method: {@code jfrconv}'s
 * pprof output (4.1 and 4.6) as a function named by the class in dotted form ({@code
 * java.lang.String}, {@code byte[]}) with line 0, where its Java methods are slashed ({@code
 * java/lang/String.repeat}); its 4.6 agent's OTLP output the same, with the frame-type mark {@code
 * _[i]} (inside a TLAB) or {@code _[k]} (outside). {@code jfrconv -o otlp} (4.6) writes no such
 * frame. The JFR events these come from have none either: their leaf is the allocating method.
 *
 * <p>The frame is dropped only when every rule holds, so a real frame is not:
 *
 * <ol>
 *   <li>the sample type is one of async-profiler's allocation types, {@code allocations} or {@code
 *       object_sampler} ({@link #appliesTo});
 *   <li>every sample's leaf is a class name: Java identifiers joined by dots, optionally with
 *       {@code []} pairs, optionally with a {@code _[i]} or {@code _[k]} mark, nothing else (no
 *       {@code /}, {@code ::}, {@code (}, {@code <}), and at line 0;
 *   <li>no leaf name appears anywhere below a leaf, where only methods are: a class is never a
 *       caller.
 * </ol>
 *
 * A profile that fails any rule keeps every frame. Feed each sample's frames, leaf first, to {@link
 * #sample}, then ask {@link #strip}.
 */
public final class AllocatedClassLeaf {

  /** A class name, dotted, with array brackets: {@code java.lang.String}, {@code byte[][]}. */
  private static final Pattern CLASS_NAME = Pattern.compile("[\\w$]+(\\.[\\w$]+)*(\\[\\])*");

  /** async-profiler's mark on an allocated class: inside ({@code i}) or outside a TLAB. */
  private static final Pattern ALLOCATION_MARK = Pattern.compile("_\\[[ik]\\]$");

  private final Set<String> leaves = new HashSet<>();
  private final Set<String> callers = new HashSet<>();
  private boolean allClasses = true;
  private long samples;

  /**
   * Whether {@code sampleType} is one of async-profiler's allocation sample types, whose stacks may
   * end with the allocated class: {@code allocations} ({@code jfrconv}, in {@code count} or, with
   * {@code --total}, {@code bytes}) or {@code object_sampler} (its agent's OTLP).
   */
  public static boolean appliesTo(String sampleType) {
    if (sampleType == null) {
      return false;
    }
    String t = sampleType.toLowerCase(Locale.ROOT);
    return t.equals("allocations") || t.equals("object_sampler");
  }

  /**
   * Records one sample record.
   *
   * @param leafName the leaf frame's function name as stored (before {@link FrameNames#symbolKey})
   * @param leafLine the leaf frame's line number, {@code 0} when none
   * @param callerNames the names of every other frame of the sample, as stored
   */
  public void sample(String leafName, long leafLine, Iterable<String> callerNames) {
    samples++;
    String bare = bare(leafName);
    if (leafLine != 0 || !CLASS_NAME.matcher(bare).matches()) {
      allClasses = false;
    }
    leaves.add(bare);
    for (String caller : callerNames) {
      callers.add(bare(caller));
    }
  }

  /**
   * Whether every sample recorded ends with the allocated class, so that frame is to be dropped.
   */
  public boolean strip() {
    if (samples == 0 || !allClasses) {
      return false;
    }
    for (String leaf : leaves) {
      if (callers.contains(leaf)) {
        return false;
      }
    }
    return true;
  }

  /** How many sample records were recorded (a writer may merge samples with one stack). */
  public long samples() {
    return samples;
  }

  /** The note a reader adds to its sample type reason when it drops the frame. */
  public String note() {
    return String.format(
        Locale.ROOT,
        "leaf frame dropped from every stack (%,d sample records): the allocated class"
            + " async-profiler adds above the allocating method",
        samples);
  }

  private static String bare(String name) {
    return name == null ? "" : ALLOCATION_MARK.matcher(name).replaceFirst("");
  }
}
