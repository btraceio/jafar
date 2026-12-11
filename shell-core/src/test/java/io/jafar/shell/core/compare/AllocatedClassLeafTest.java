package io.jafar.shell.core.compare;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * When an async-profiler allocation profile's leaf frame is the allocated class (D6 W3), and when
 * it is a real frame that must be kept. The real files are read in {@code RealPprofProfilesTest}
 * and {@code RealOtlpProfilesTest}.
 */
class AllocatedClassLeafTest {

  @Test
  void onlyAsyncProfilersAllocationTypesApply() {
    assertTrue(AllocatedClassLeaf.appliesTo("allocations"));
    assertTrue(AllocatedClassLeaf.appliesTo("object_sampler"));
    assertFalse(AllocatedClassLeaf.appliesTo("alloc_space"));
    assertFalse(AllocatedClassLeaf.appliesTo("alloc_objects"));
    assertFalse(AllocatedClassLeaf.appliesTo("cpu"));
    assertFalse(AllocatedClassLeaf.appliesTo(null));
  }

  @Test
  void classLeavesAsJfrconvAndTheAgentWriteThemAreDropped() {
    AllocatedClassLeaf leaves = new AllocatedClassLeaf();
    leaves.sample("byte[]", 0, List.of("java/lang/String.repeat", "RealProf.allocate"));
    leaves.sample("java.lang.String", 0, List.of("java/lang/String.repeat"));
    leaves.sample("java.lang.Object[]_[i]", 0, List.of("java/util/Arrays.copyOf"));
    leaves.sample("RealProf$Node_[k]", 0, List.of("RealProf.allocate"));
    leaves.sample("int[][]", 0, List.of("RealProf.allocate"));
    assertTrue(leaves.strip());
  }

  @Test
  void aLeafWithALineIsAMethod() {
    // jfrconv -o otlp (4.6) writes no class frame; its leaves are methods with line numbers, and
    // a default-package method has a class name's shape.
    AllocatedClassLeaf leaves = new AllocatedClassLeaf();
    leaves.sample("byte[]", 0, List.of("RealProf.allocate"));
    leaves.sample("RealProf.allocate", 46, List.of("RealProf.main"));
    assertFalse(leaves.strip());
  }

  @Test
  void aSlashedOrNativeLeafIsAMethod() {
    for (String leaf :
        List.of(
            "java/lang/String.repeat",
            "Compile::Compile",
            "java.lang.String.<init>",
            "byte[]_[j]")) {
      AllocatedClassLeaf leaves = new AllocatedClassLeaf();
      leaves.sample("byte[]", 0, List.of("RealProf.allocate"));
      leaves.sample(leaf, 0, List.of("RealProf.allocate"));
      assertFalse(leaves.strip(), leaf);
    }
  }

  @Test
  void aLeafThatIsAlsoACallerIsAMethod() {
    // A class never calls anything; a name seen below a leaf is a method.
    AllocatedClassLeaf leaves = new AllocatedClassLeaf();
    leaves.sample("RealProf.allocate", 0, List.of("RealProf.main"));
    leaves.sample("RealProf.helper", 0, List.of("RealProf.allocate", "RealProf.main"));
    assertFalse(leaves.strip());
  }

  @Test
  void noSamplesDropNothing() {
    assertFalse(new AllocatedClassLeaf().strip());
  }
}
