package io.jafar.parser.internal_api;

import io.jafar.parser.api.ParserContext;

/**
 * The parser's access to state of a {@link ParserContext} that is not part of its public API.
 * {@link ParserContext} installs the access when its class is initialized; only the chunk parser,
 * in this package, uses it. Not for use outside the parser.
 */
public final class ParserContextAccess {
  /** Sets a context's internal state; implemented by {@link ParserContext}. */
  public interface Access {
    /**
     * Records whether the chunk the context reads is a VIREL native chunk.
     *
     * @param context the context
     * @param nativeChunk {@code true} for a VIREL native chunk
     */
    void setNativeChunk(ParserContext context, boolean nativeChunk);
  }

  private static Access access;

  private ParserContextAccess() {}

  /**
   * Installs the access; {@link ParserContext} calls this once, when its class is initialized.
   *
   * @param a the access
   * @throws IllegalStateException if an access is already installed
   */
  public static synchronized void install(Access a) {
    if (access != null) {
      throw new IllegalStateException("ParserContext access is already installed");
    }
    access = a;
  }

  /**
   * Records whether the chunk {@code context} reads is a VIREL native chunk. A context exists only
   * once its class is initialized, so the access is installed by then.
   */
  static void setNativeChunk(ParserContext context, boolean nativeChunk) {
    Access a;
    synchronized (ParserContextAccess.class) {
      a = access;
    }
    a.setNativeChunk(context, nativeChunk);
  }
}
