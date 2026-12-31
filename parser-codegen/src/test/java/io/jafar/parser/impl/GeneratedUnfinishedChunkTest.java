package io.jafar.parser.impl;

/** Run the same unfinished-tail checks with the generated untyped reader on the classpath. */
class GeneratedUnfinishedChunkTest extends UnfinishedChunkTest {
  @Override
  boolean generatedReader() {
    return true;
  }
}
