package io.jafar.shell.core.analysis;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** {@link JfrAnalyses#isNativeFrame}: constructors are Java frames, C++ symbols are native. */
class NativeFrameTest {

  @Test
  void constructorsAndClassInitializersAreJava() {
    assertFalse(JfrAnalyses.isNativeFrame("<init>"));
    assertFalse(JfrAnalyses.isNativeFrame("<clinit>"));
    assertFalse(JfrAnalyses.isNativeFrame("java.lang.invoke.MethodHandle.<init>"));
    assertFalse(JfrAnalyses.isNativeFrame("RealProf$Hasher.<init>"));
    assertFalse(JfrAnalyses.isNativeFrame("com.example.Foo.<clinit>"));
  }

  @Test
  void cppAndNativeSymbolsStayNative() {
    assertTrue(JfrAnalyses.isNativeFrame("Compile::Compile"));
    assertTrue(JfrAnalyses.isNativeFrame("GrowableArray<int>::append"));
    assertTrue(JfrAnalyses.isNativeFrame("_raw_spin_unlock_irqrestore"));
    assertTrue(JfrAnalyses.isNativeFrame("Atomic::cmpxchg"));
    assertFalse(JfrAnalyses.isNativeFrame("java.lang.String.indexOf"));
  }
}
