package io.jafar.shell;

import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.VirelContainer;
import io.jafar.shell.cli.CommandDispatcher;
import io.jafar.shell.cli.ShellCompleter;
import io.jafar.shell.core.QueryEvaluator;
import io.jafar.shell.core.Session;
import io.jafar.shell.core.SessionManager;
import io.jafar.shell.core.ShellModule;
import io.jafar.shell.core.TuiAdapter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jline.reader.Completer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shell module for JFR analysis. Provides JFR and VIREL file support for the Jafar shell.
 *
 * <p>Discovered via ServiceLoader.
 */
public final class JfrModule implements ShellModule {

  private static final Logger LOG = LoggerFactory.getLogger(JfrModule.class);

  // JFR files start with "FLR\0" magic bytes
  private static final byte[] JFR_MAGIC = {0x46, 0x4C, 0x52, 0x00};

  // VIREL native chunk files start with "VIRL"; the magic of a container is VirelContainer's
  private static final byte[] VIRL_MAGIC = {0x56, 0x49, 0x52, 0x4C};

  private static final int HEAD_SIZE = 8; // the longest magic, a container's

  @Override
  public String getId() {
    return "jfr";
  }

  @Override
  public String getDisplayName() {
    return "JFR Analyzer";
  }

  @Override
  public Set<String> getSupportedExtensions() {
    // Printed by the shell: a fixed order, where Set.of's changes from run to run
    return Collections.unmodifiableSet(new LinkedHashSet<>(List.of("jfr", "virl", "virc")));
  }

  @Override
  public boolean canHandle(Path path) {
    if (!Files.isRegularFile(path)) {
      return false;
    }
    // Check magic bytes for robustness
    try (FileChannel fc = FileChannel.open(path, StandardOpenOption.READ)) {
      ByteBuffer buf = ByteBuffer.allocate(HEAD_SIZE);
      int read;
      do {
        read = fc.read(buf);
      } while (read >= 0 && buf.hasRemaining());
      byte[] head = buf.array();
      int length = buf.position();
      return startsWith(head, length, JFR_MAGIC)
          || startsWith(head, length, VIRL_MAGIC)
          || VirelContainer.isContainer(head, length);
    } catch (IOException e) {
      LOG.debug("Failed to check magic bytes for {}: {}", path, e.getMessage());
      // Fall back to extension check
      return ShellModule.super.canHandle(path);
    }
  }

  private static boolean startsWith(byte[] head, int length, byte[] magic) {
    return length >= magic.length && Arrays.equals(head, 0, magic.length, magic, 0, magic.length);
  }

  @Override
  public Session createSession(Path path, Object context) throws Exception {
    return new JFRSession(path, ParsingContext.create());
  }

  @Override
  public QueryEvaluator getQueryEvaluator() {
    return new JfrQueryEvaluator();
  }

  @SuppressWarnings("unchecked")
  @Override
  public Completer getCompleter(SessionManager<?> sessions, Object context) {
    CommandDispatcher dispatcher = context instanceof CommandDispatcher cd ? cd : null;
    // Erasure-safe: any SessionManager<? extends Session> is the same object as a
    // SessionManager<Session>; ShellCompleter narrows per-call where it needs JFRSession.
    return new ShellCompleter((SessionManager<io.jafar.shell.core.Session>) sessions, dispatcher);
  }

  @Override
  public List<String> getExamples() {
    return List.of(
        "show events/jdk.ExecutionSample | top(10)",
        "show events/jdk.GCPhasePause | stats(duration)",
        "show events/jdk.ObjectAllocationSample | groupBy(objectClass/name)",
        "show metadata",
        "show constants/jdk.types.Symbol | head(20)");
  }

  @Override
  public TuiAdapter createTuiAdapter(SessionManager<?> sessions, Object context) {
    return new JfrTuiAdapter(sessions, context);
  }

  @Override
  public io.jafar.shell.core.compare.ProfileReader profileReader() {
    return new io.jafar.shell.core.compare.JfrCompare();
  }

  @Override
  public int getPriority() {
    return 0;
  }

  @Override
  public void initialize() {
    LOG.debug("JFR module initialized");
  }

  @Override
  public void shutdown() {
    LOG.debug("JFR module shutdown");
  }
}
