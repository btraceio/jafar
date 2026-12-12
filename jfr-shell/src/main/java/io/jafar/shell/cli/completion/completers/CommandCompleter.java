package io.jafar.shell.cli.completion.completers;

import io.jafar.shell.cli.completion.CompletionContext;
import io.jafar.shell.cli.completion.CompletionContextType;
import io.jafar.shell.cli.completion.ContextCompleter;
import io.jafar.shell.cli.completion.MetadataService;
import java.util.List;
import java.util.Locale;
import org.jline.reader.Candidate;

/** Completer for shell commands (first word on the line). */
public final class CommandCompleter implements ContextCompleter {

  private static final String[] COMMANDS = {
    "open",
    "connect",
    "tail",
    "sessions",
    "use",
    "session",
    "close",
    "info",
    "events", // Alias for 'show events'
    "constants", // Alias for 'cp'
    "show",
    "metadata",
    "chunks",
    "chunk",
    "cp",
    "index",
    "set",
    "let",
    "vars",
    "unset",
    "echo",
    "invalidate", // Variables
    "if",
    "elif",
    "else",
    "endif", // Conditionals
    "script",
    "record", // Scripting
    "ask",
    "as-query",
    "explain",
    "analyze",
    "llm", // LLM
    "help",
    "exit",
    "quit"
  };

  private final boolean liveCommands;

  /** Default: live commands ({@code connect}/{@code tail}) offered — jfr-shell hosts. */
  public CommandCompleter() {
    this(true);
  }

  /**
   * @param liveCommands when {@code false}, the live-streaming commands are skipped by EXACT name
   *     (never prefix filtering — {@code constants} must keep completing for the {@code const}
   *     prefix)
   */
  public CommandCompleter(boolean liveCommands) {
    this.liveCommands = liveCommands;
  }

  @Override
  public boolean canHandle(CompletionContext ctx) {
    return ctx.type() == CompletionContextType.COMMAND;
  }

  @Override
  public void complete(
      CompletionContext ctx, MetadataService metadata, List<Candidate> candidates) {
    String partial = ctx.partialInput().toLowerCase(Locale.ROOT);
    for (String cmd : COMMANDS) {
      if (!liveCommands && (cmd.equals("connect") || cmd.equals("tail"))) {
        continue; // live streaming is a host-shell capability (issue #92)
      }
      if (cmd.startsWith(partial)) {
        candidates.add(new Candidate(cmd));
      }
    }
  }
}
