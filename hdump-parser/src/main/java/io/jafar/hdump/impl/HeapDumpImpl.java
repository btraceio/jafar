package io.jafar.hdump.impl;

import io.jafar.hdump.api.GcRoot;
import io.jafar.hdump.api.HeapClass;
import io.jafar.hdump.api.HeapDump;
import io.jafar.hdump.api.HeapDumpParser;
import io.jafar.hdump.api.HeapDumpParser.ParserOptions;
import io.jafar.hdump.api.HeapObject;
import io.jafar.hdump.api.PathStep;
import io.jafar.hdump.index.InboundCountReader;
import io.jafar.hdump.index.InboundIndexBuilder;
import io.jafar.hdump.index.IndexFormat;
import io.jafar.hdump.index.IndexWriter;
import io.jafar.hdump.index.ObjectIndexReader;
import io.jafar.hdump.internal.BasicType;
import io.jafar.hdump.internal.HeapTag;
import io.jafar.hdump.internal.HprofReader;
import io.jafar.hdump.internal.HprofReader.RecordHeader;
import io.jafar.hdump.internal.HprofTag;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Implementation of HeapDump interface. Parses HPROF files and provides access to heap data. */
public final class HeapDumpImpl implements HeapDump {

  private static final Logger LOG = LoggerFactory.getLogger(HeapDumpImpl.class);

  private final Path path;
  private final HprofReader reader;
  private final ParserOptions options;

  // String table: ID -> String
  private final Long2ObjectMap<String> strings = new Long2ObjectOpenHashMap<>();

  // Class table: ID -> HeapClassImpl
  private final Long2ObjectMap<HeapClassImpl> classesById = new Long2ObjectOpenHashMap<>();
  private final Map<String, HeapClassImpl> classesByName = new HashMap<>();

  // Object cache: ID -> HeapObjectImpl (lazily populated)
  // In-memory mode: unbounded fastutil map (fast, but can OOM on large heaps)
  // Indexed mode: bounded LRU cache (prevents OOM, ~40 bytes per cached object)
  private final Long2ObjectMap<HeapObjectImpl> objectsByIdUnbounded =
      new Long2ObjectOpenHashMap<>();
  private LruCache<Long, HeapObjectImpl> objectsByIdLru; // null in in-memory mode

  // Index-based parsing fields - INDEXED MODE ONLY
  private ObjectIndexReader objectIndexReader; // null in in-memory mode
  private InboundCountReader inboundCountReader; // null until first retained-size query
  private io.jafar.hdump.index.RetainedSizeReader
      retainedSizeReader; // null until retained sizes computed
  private io.jafar.hdump.index.ClassInstancesOffsetReader
      classInstancesOffsetReader; // null if index not available
  private io.jafar.hdump.index.ClassInstancesDataReader
      classInstancesDataReader; // null if index not available
  private Long2IntOpenHashMap addressToId32; // 64-bit address -> 32-bit ID mapping
  private it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap
      classId32ToAddress; // 32-bit class ID -> 64-bit address (INDEXED mode)
  private it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
      classAddressToId32; // 64-bit address -> 32-bit class ID (INDEXED mode, reverse lookup)
  private it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap
      id32ToAddress; // 32-bit object ID -> 64-bit address (INDEXED mode, for GC roots)
  private LongOpenHashSet classAddresses; // Addresses that are class objects (INDEXED mode)
  private Path indexDir; // directory containing index files
  private volatile boolean inboundIndexBuilt = false;

  // GC roots
  private final List<GcRootImpl> gcRoots = new ArrayList<>();

  // Statistics
  private int objectCount = 0;
  private long totalHeapSize = 0;
  private volatile boolean dominatorsComputed = false;
  private volatile boolean fullDominatorTreeComputed = false;

  // Dominator children map: dominator ID -> list of dominated object IDs
  // Built during full dominator tree computation for O(1) lookup
  private DominatorTreeComputer.Children dominatorChildrenMap;

  // INDEXED mode, after computeFullDominatorTree: immediate dominator per node (id32 + 1), as a
  // node (0: none — a GC root or reachable from several roots; -1: not reachable)
  private volatile int[] indexedIdom;

  // INDEXED mode: exact retained sizes by id32, kept in heap only when the full dominator tree
  // could not replace retained.idx (read-only index directory, a platform that refuses to replace
  // a mapped file); null otherwise
  private volatile long[] heapRetainedSizes;

  /** Temporary storage for GC root data during Pass 2 (indexed mode). */
  private static class GcRootData {
    final GcRoot.Type type;
    final long objectAddress;
    final int threadSerial;
    final int frameNumber;

    GcRootData(GcRoot.Type type, long objectAddress, int threadSerial, int frameNumber) {
      this.type = type;
      this.objectAddress = objectAddress;
      this.threadSerial = threadSerial;
      this.frameNumber = frameNumber;
    }
  }

  /** Temporary storage for object index entries during Pass 2. */
  private static class ObjectEntry {
    final int objectId32;
    final long fileOffset;
    final int dataSize;
    final int classId;
    final int arrayLength;
    final byte flags;
    final byte elementType;

    ObjectEntry(
        int objectId32,
        long fileOffset,
        int dataSize,
        int classId,
        int arrayLength,
        byte flags,
        byte elementType) {
      this.objectId32 = objectId32;
      this.fileOffset = fileOffset;
      this.dataSize = dataSize;
      this.classId = classId;
      this.arrayLength = arrayLength;
      this.flags = flags;
      this.elementType = elementType;
    }
  }

  private HeapDumpImpl(Path path, HprofReader reader, ParserOptions options) {
    this.path = path;
    this.reader = reader;
    this.options = options;
  }

  /**
   * Parses a heap dump file.
   *
   * @param path path to the HPROF file
   * @param options parser options
   * @param progressCallback optional progress callback
   * @return parsed heap dump
   * @throws IOException if parsing fails
   */
  public static HeapDump parse(
      Path path, ParserOptions options, HeapDumpParser.ProgressCallback progressCallback)
      throws IOException {
    if (progressCallback != null) {
      progressCallback.onProgress(0.0, "Opening heap dump file");
    }

    HprofReader reader = new HprofReader(path);
    HeapDumpImpl dump = new HeapDumpImpl(path, reader, options);

    if (options.parsingMode() == HeapDumpParser.ParsingMode.INDEXED) {
      dump.parseTwoPass(progressCallback);
    } else {
      dump.parseRecords(progressCallback);
    }

    if (options.computeDominators()) {
      dump.computeDominators();
    }
    return dump;
  }

  private void parseRecords(HeapDumpParser.ProgressCallback progressCallback) throws IOException {
    reader.reset();
    LOG.debug("Parsing heap dump: {}", path);

    long fileSize = reader.getFileSize();
    long lastProgressReport = 0;
    final long progressInterval = fileSize / 100; // Report every 1%

    while (reader.hasMoreRecords()) {
      RecordHeader header = reader.readRecordHeader();
      if (header == null) break;

      switch (header.tag()) {
        case HprofTag.UTF8 -> parseUtf8(header);
        case HprofTag.LOAD_CLASS -> parseLoadClass(header);
        case HprofTag.HEAP_DUMP, HprofTag.HEAP_DUMP_SEGMENT -> parseHeapDump(header);
        default -> reader.skipRecordBody(header);
      }

      // Report progress periodically
      if (progressCallback != null && fileSize > 0) {
        long currentPos = reader.position();
        if (currentPos - lastProgressReport > progressInterval) {
          double progress = (double) currentPos / fileSize;
          progressCallback.onProgress(progress, "Parsing");
          lastProgressReport = currentPos;
        }
      }
    }

    // Final progress update
    if (progressCallback != null) {
      progressCallback.onProgress(1.0, "Complete");
    }

    LOG.debug(
        "Parsed {} classes, {} objects, {} GC roots",
        classesById.size(),
        objectCount,
        gcRoots.size());
  }

  /**
   * Two-pass parsing for index-based mode (large heaps).
   *
   * <p>Pass 1: Collect object addresses and build address-to-ID mapping
   *
   * <p>Pass 2: Build indexes with object metadata
   *
   * <p>Optimization: If valid indexes already exist (including objectmap.idx), skip BOTH passes.
   *
   * <p>Memory usage: ~3.5 GB for 114M objects (vs 25 GB for in-memory)
   *
   * <p>Parse time: ~90 seconds for 114M objects first time, ~2-5 seconds with existing indexes
   */
  private void parseTwoPass(HeapDumpParser.ProgressCallback progressCallback) throws IOException {
    if (progressCallback != null) {
      progressCallback.onProgress(0.0, "Initializing heap dump parser");
    }

    // Create index directory alongside heap dump
    indexDir = path.getParent().resolve(path.getFileName().toString() + ".idx");
    Files.createDirectories(indexDir);

    if (progressCallback != null) {
      progressCallback.onProgress(0.0, "Checking for existing indexes");
    }

    // Check if valid indexes already exist
    boolean hasValidIndexes = checkValidIndexes();

    // Initialize bounded LRU cache for object instances (prevents OOM on large heaps)
    objectsByIdLru = new LruCache<>(options.objectCacheSize());
    LOG.debug(
        "Initialized object cache with max size: {} (~{}MB)",
        options.objectCacheSize(),
        (options.objectCacheSize() * 40L) / (1024 * 1024));

    if (hasValidIndexes) {
      // Fast path: Load from existing indexes, skip both Pass 1 and Pass 2
      LOG.info("Found valid index files in {}, skipping heap scan", indexDir);

      if (progressCallback != null) {
        progressCallback.onProgress(0.0, "Loading object address mappings");
      }

      // Load address mappings from objectmap.idx (replaces Pass 1)
      loadObjectAddressMappings();

      if (progressCallback != null) {
        progressCallback.onProgress(0.25, "Loading class metadata");
      }

      // Parse class metadata (needed for queries)
      parseAllClasses(progressCallback);

      if (progressCallback != null) {
        progressCallback.onProgress(0.50, "Loading reference indices");
      }

      // Load inbound index if available (avoids rebuild on first retained size query)
      Path inboundIndexPath = indexDir.resolve(IndexFormat.INBOUND_INDEX_NAME);
      if (Files.exists(inboundIndexPath)) {
        try {
          inboundCountReader = new InboundCountReader(indexDir);
          inboundIndexBuilt = true;
          LOG.debug("Loaded pre-built inbound index from {}", inboundIndexPath);
        } catch (java.io.IOException e) {
          LOG.warn("Failed to load inbound.idx, will rebuild on first query: {}", e.getMessage());
          inboundCountReader = null;
          inboundIndexBuilt = false;
        }
      }

      if (progressCallback != null) {
        progressCallback.onProgress(0.75, "Loading retained sizes");
      }

      // Load retained sizes if available (avoids recomputation on first query)
      Path retainedIndexPath = indexDir.resolve(IndexFormat.RETAINED_INDEX_NAME);
      if (Files.exists(retainedIndexPath)) {
        try {
          retainedSizeReader = new io.jafar.hdump.index.RetainedSizeReader(indexDir);
          dominatorsComputed = true; // Mark as computed to skip recomputation
          LOG.debug("Loaded pre-computed retained sizes from {}", retainedIndexPath);
        } catch (java.io.IOException e) {
          LOG.warn(
              "Failed to load retained.idx, will recompute on first query: {}", e.getMessage());
          retainedSizeReader = null;
          dominatorsComputed = false;
        }
      }

      if (progressCallback != null) {
        progressCallback.onProgress(1.0, "Index loading complete");
      }

      LOG.debug(
          "Loaded indexes: {} address mappings, {} classes",
          id32ToAddress.size(),
          classesById.size());
    } else {
      // Slow path: Full two-pass parsing
      LOG.debug("Two-pass parsing: building indexes in {}", indexDir);

      // Initialize class address tracking
      classAddresses = new LongOpenHashSet();

      // Pass 1: Collect addresses (28% of parse time - fast scan, no parsing)
      if (progressCallback != null) {
        progressCallback.onProgress(0.0, "Pass 1/2: Collecting addresses");
      }

      LongArrayList objectAddresses = new LongArrayList();
      collectObjectAddresses(objectAddresses, progressCallback);

      // Sort and create address-to-ID mapping
      objectAddresses.sort(null);
      addressToId32 = new Long2IntOpenHashMap(objectAddresses.size());
      addressToId32.defaultReturnValue(-1);
      id32ToAddress = new Int2LongOpenHashMap(objectAddresses.size());
      id32ToAddress.defaultReturnValue(-1L);
      for (int i = 0; i < objectAddresses.size(); i++) {
        long address = objectAddresses.getLong(i);
        addressToId32.put(address, i);
        id32ToAddress.put(i, address);
      }

      // objectCount excludes class objects (classes are accessed via getClasses(), not
      // getObjects())
      objectCount = objectAddresses.size() - classAddresses.size();
      LOG.debug(
          "Pass 1 complete: collected {} object addresses ({} classes, {} objects)",
          objectAddresses.size(),
          classAddresses.size(),
          objectCount);

      // Parse class metadata (28-30% - classes needed for Pass 2 reference extraction)
      if (progressCallback != null) {
        progressCallback.onProgress(0.28, "Pass 1/2: Parsing class metadata");
      }
      parseAllClasses(progressCallback);

      if (progressCallback != null) {
        progressCallback.onProgress(0.3, "Pass 1/2: Complete");
      }

      // Pass 2: Build indexes (70% of parse time)
      if (progressCallback != null) {
        progressCallback.onProgress(0.3, "Pass 2/2: Building indexes");
      }

      buildIndexes(progressCallback);

      LOG.debug("Pass 2 complete: indexes built");

      if (progressCallback != null) {
        progressCallback.onProgress(1.0, "Pass 2/2: Complete");
      }
    }

    // Open index reader for lazy loading
    objectIndexReader = new ObjectIndexReader(indexDir);

    // Load class ID mapping for reverse lookup
    loadClassIdMapping();

    // Load GC roots from index
    loadGcRoots();

    // Load class-instances index if available (optional optimization index)
    Path offsetIndexPath = indexDir.resolve(IndexFormat.CLASSINSTANCES_OFFSET_INDEX_NAME);
    Path dataIndexPath = indexDir.resolve(IndexFormat.CLASSINSTANCES_DATA_INDEX_NAME);

    if (Files.exists(offsetIndexPath) && Files.exists(dataIndexPath)) {
      try {
        classInstancesOffsetReader = new io.jafar.hdump.index.ClassInstancesOffsetReader(indexDir);
        classInstancesDataReader = new io.jafar.hdump.index.ClassInstancesDataReader(indexDir);
        LOG.debug("Loaded class-instances index for fast type-filtered queries");
      } catch (IOException e) {
        LOG.warn("Failed to load class-instances index: {}", e.getMessage());
        classInstancesOffsetReader = null;
        classInstancesDataReader = null;
      }
    } else {
      LOG.debug("Class-instances index not available (will be built on first parse)");
    }

    loadInstanceCounts();

    LOG.debug(
        "Parsed {} classes, {} objects, {} GC roots (indexed mode)",
        classesById.size(),
        objectCount,
        gcRoots.size());
  }

  /**
   * Check if valid index files already exist. Validates magic numbers and versions for required
   * index files.
   *
   * @return true if all required indexes exist and are valid, false otherwise
   */
  private boolean checkValidIndexes() {
    try {
      // Check if index directory exists
      if (!Files.exists(indexDir) || !Files.isDirectory(indexDir)) {
        return false;
      }

      // Required index files that must exist and be valid
      Path objectsIndex = indexDir.resolve(IndexFormat.OBJECTS_INDEX_NAME);
      Path objectmapIndex = indexDir.resolve(IndexFormat.OBJECTMAP_INDEX_NAME);
      Path classmapIndex = indexDir.resolve(IndexFormat.CLASSMAP_INDEX_NAME);
      Path gcrootsIndex = indexDir.resolve(IndexFormat.GCROOTS_INDEX_NAME);

      // Check all required files exist
      if (!Files.exists(objectsIndex)
          || !Files.exists(objectmapIndex)
          || !Files.exists(classmapIndex)
          || !Files.exists(gcrootsIndex)) {
        return false;
      }

      // Validate objects.idx
      if (!validateIndexFile(objectsIndex, IndexFormat.OBJECTS_INDEX_MAGIC)) {
        LOG.debug("Invalid objects.idx, will rebuild indexes");
        return false;
      }

      // Validate objectmap.idx
      if (!validateIndexFile(objectmapIndex, IndexFormat.OBJECTMAP_INDEX_MAGIC)) {
        LOG.debug("Invalid objectmap.idx, will rebuild indexes");
        return false;
      }

      // Validate classmap.idx
      if (!validateIndexFile(classmapIndex, IndexFormat.CLASSMAP_INDEX_MAGIC)) {
        LOG.debug("Invalid classmap.idx, will rebuild indexes");
        return false;
      }

      // Validate gcroots.idx
      if (!validateIndexFile(gcrootsIndex, IndexFormat.GCROOTS_INDEX_MAGIC)) {
        LOG.debug("Invalid gcroots.idx, will rebuild indexes");
        return false;
      }

      // Validate class-instances indexes (both required if either exists)
      Path offsetIndex = indexDir.resolve(IndexFormat.CLASSINSTANCES_OFFSET_INDEX_NAME);
      Path dataIndex = indexDir.resolve(IndexFormat.CLASSINSTANCES_DATA_INDEX_NAME);

      boolean hasOffset = Files.exists(offsetIndex);
      boolean hasData = Files.exists(dataIndex);

      if (hasOffset != hasData) {
        LOG.debug(
            "Mismatched class-instances indexes (offset={}, data={}), will rebuild indexes",
            hasOffset,
            hasData);
        return false;
      }

      if (hasOffset) {
        if (!validateIndexFile(offsetIndex, IndexFormat.CLASSINSTANCES_OFFSET_MAGIC)) {
          LOG.debug("Invalid classinstances-offset.idx, will rebuild indexes");
          return false;
        }
        if (!validateIndexFile(dataIndex, IndexFormat.CLASSINSTANCES_DATA_MAGIC)) {
          LOG.debug("Invalid classinstances-data.idx, will rebuild indexes");
          return false;
        }
      }

      return true;
    } catch (Exception e) {
      LOG.debug("Error checking index validity: {}", e.getMessage());
      return false;
    }
  }

  /**
   * Validate an index file's header (magic number and version).
   *
   * @param indexFile path to index file
   * @param expectedMagic expected magic number
   * @return true if file is valid, false otherwise
   */
  private boolean validateIndexFile(Path indexFile, int expectedMagic) {
    try (var channel =
        java.nio.channels.FileChannel.open(indexFile, java.nio.file.StandardOpenOption.READ)) {
      if (channel.size() < IndexFormat.HEADER_SIZE) {
        return false; // File too small to contain header
      }

      var buffer =
          channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, IndexFormat.HEADER_SIZE);

      // Check magic number
      int magic = buffer.getInt();
      if (magic != expectedMagic) {
        return false;
      }

      // Check version
      int version = buffer.getInt();
      if (version != IndexFormat.FORMAT_VERSION) {
        LOG.debug(
            "Index file {} has version {}, expected {}",
            indexFile.getFileName(),
            version,
            IndexFormat.FORMAT_VERSION);
        return false;
      }

      return true;
    } catch (Exception e) {
      return false;
    }
  }

  /**
   * Load object address mappings from objectmap.idx. This allows skipping Pass 1 (address
   * collection) when reopening a heap dump.
   *
   * @throws IOException if file cannot be read
   */
  private void loadObjectAddressMappings() throws IOException {
    Path objectmapFile = indexDir.resolve(IndexFormat.OBJECTMAP_INDEX_NAME);

    try (var channel =
        java.nio.channels.FileChannel.open(objectmapFile, java.nio.file.StandardOpenOption.READ)) {
      var buffer = channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, channel.size());

      // Read header
      int magic = buffer.getInt();
      if (magic != IndexFormat.OBJECTMAP_INDEX_MAGIC) {
        throw new IOException("Invalid objectmap.idx magic number: " + Integer.toHexString(magic));
      }

      int version = buffer.getInt();
      if (version != IndexFormat.FORMAT_VERSION) {
        throw new IOException("Unsupported objectmap.idx version: " + version);
      }

      long entryCount = buffer.getLong();
      buffer.getInt(); // skip flags

      if (entryCount > Integer.MAX_VALUE) {
        throw new IOException(
            "Object map too large: " + entryCount + " entries (max " + Integer.MAX_VALUE + ")");
      }
      int entryCountInt = (int) entryCount;

      // Initialize address mapping with correct size
      addressToId32 = new Long2IntOpenHashMap(entryCountInt);
      addressToId32.defaultReturnValue(-1);
      id32ToAddress = new Int2LongOpenHashMap(entryCountInt);
      id32ToAddress.defaultReturnValue(-1L);

      // Load mappings
      for (int i = 0; i < entryCount; i++) {
        int objectId32 = buffer.getInt();
        long objectAddress64 = buffer.getLong();

        addressToId32.put(objectAddress64, objectId32);
        id32ToAddress.put(objectId32, objectAddress64);
      }

      // Count classes vs objects (classes tracked separately)
      classAddresses = new LongOpenHashSet();
      // Class addresses will be loaded from classmap.idx
      objectCount = (int) entryCount; // Will be adjusted after loading classmap

      LOG.debug("Loaded {} address mappings from objectmap.idx", entryCount);
    }
  }

  /** Pass 1: Collect all object addresses in single scan. */
  private void collectObjectAddresses(
      LongArrayList objectAddresses, HeapDumpParser.ProgressCallback progressCallback)
      throws IOException {
    reader.reset();

    long fileSize = Files.size(path);
    long lastProgressReport = 0;
    long progressInterval = fileSize / 100; // Report every 1% of file

    while (reader.hasMoreRecords()) {
      RecordHeader header = reader.readRecordHeader();
      if (header == null) break;

      switch (header.tag()) {
        case HprofTag.UTF8 -> parseUtf8(header);
        case HprofTag.LOAD_CLASS -> parseLoadClass(header);
        case HprofTag.HEAP_DUMP, HprofTag.HEAP_DUMP_SEGMENT ->
            collectAddressesFromHeapDump(header, objectAddresses);
        default -> reader.skipRecordBody(header);
      }

      // Report progress periodically (Pass 1 is 0-28% of total)
      if (progressCallback != null && fileSize > 0) {
        long currentPos = reader.position();
        if (currentPos - lastProgressReport > progressInterval) {
          double fileProgress = (double) currentPos / fileSize;
          double totalProgress = fileProgress * 0.28; // Pass 1 is 28% of total
          progressCallback.onProgress(totalProgress, "Pass 1/2: Collecting addresses");
          lastProgressReport = currentPos;
        }
      }
    }
  }

  private void collectAddressesFromHeapDump(RecordHeader header, LongArrayList objectAddresses)
      throws IOException {
    long endPos = header.bodyPosition() + header.length();

    while (reader.position() < endPos) {
      int subTag = reader.readU1();

      switch (subTag) {
        case HeapTag.INSTANCE_DUMP -> {
          long objId = reader.readId();
          objectAddresses.add(objId);
          reader.readI4(); // stack trace
          reader.readId(); // class ID
          int dataSize = reader.readI4();
          reader.skip(dataSize);
        }
        case HeapTag.OBJ_ARRAY_DUMP -> {
          long objId = reader.readId();
          objectAddresses.add(objId);
          reader.readI4(); // stack trace
          int length = reader.readI4();
          reader.readId(); // array class ID
          reader.skip((long) length * reader.getIdSize());
        }
        case HeapTag.PRIM_ARRAY_DUMP -> {
          long objId = reader.readId();
          objectAddresses.add(objId);
          reader.readI4(); // stack trace
          int length = reader.readI4();
          int elemType = reader.readU1();
          int elemSize = BasicType.sizeOf(elemType, reader.getIdSize());
          reader.skip((long) length * elemSize);
        }
        case HeapTag.CLASS_DUMP -> {
          // Just collect class address - defer parsing to separate phase
          long classId = reader.readId();
          objectAddresses.add(classId);
          classAddresses.add(classId); // Mark as class for filtering

          // Skip the rest of CLASS_DUMP for now (will parse in separate phase)
          reader.readI4(); // stack trace
          reader.readId(); // super class
          reader.readId(); // class loader
          reader.readId(); // signers
          reader.readId(); // protection domain
          reader.readId(); // reserved
          reader.readId(); // reserved
          reader.readI4(); // instance size
          // Skip constant pool
          int cpSize = reader.readU2();
          for (int i = 0; i < cpSize; i++) {
            reader.readU2();
            int type = reader.readU1();
            reader.readValue(type);
          }
          // Skip static fields
          int staticCount = reader.readU2();
          for (int i = 0; i < staticCount; i++) {
            reader.readId();
            int type = reader.readU1();
            reader.readValue(type);
          }
          // Skip instance fields
          int fieldCount = reader.readU2();
          for (int i = 0; i < fieldCount; i++) {
            reader.readId();
            reader.readU1();
          }
        }
        default -> skipGcRoot(subTag);
      }

      // Verify we haven't read past segment end
      if (reader.position() > endPos) {
        throw new IOException(
            "Read past HEAP_DUMP segment boundary! "
                + "Position: "
                + reader.position()
                + ", endPos: "
                + endPos
                + ", last subTag: 0x"
                + Integer.toHexString(subTag));
      }
    }
  }

  /**
   * Parse UTF8, LOAD_CLASS, and CLASS_DUMP records to populate class metadata. This is done after
   * Pass 1 address collection but before Pass 2 index building, or during fast path when loading
   * from existing indexes.
   */
  private void parseAllClasses(HeapDumpParser.ProgressCallback progressCallback)
      throws IOException {
    reader.reset();

    while (reader.hasMoreRecords()) {
      RecordHeader header = reader.readRecordHeader();
      if (header == null) break;

      switch (header.tag()) {
        case HprofTag.UTF8 -> parseUtf8(header);
        case HprofTag.LOAD_CLASS -> parseLoadClass(header);
        case HprofTag.HEAP_DUMP, HprofTag.HEAP_DUMP_SEGMENT -> parseClassesFromHeapDump(header);
        default -> reader.skipRecordBody(header);
      }
    }

    LOG.debug("Parsed {} classes with {} string constants", classesById.size(), strings.size());
  }

  /** Parse only CLASS_DUMP records from a heap dump segment. */
  private void parseClassesFromHeapDump(RecordHeader header) throws IOException {
    long endPos = header.bodyPosition() + header.length();

    while (reader.position() < endPos) {
      int subTag = reader.readU1();

      if (subTag == HeapTag.CLASS_DUMP) {
        parseClassDump();
      } else {
        // Skip all other record types (we only want CLASS_DUMP)
        skipNonClassRecord(subTag);
      }
    }
  }

  /** Skip a non-CLASS_DUMP heap record during class parsing phase. */
  private void skipNonClassRecord(int subTag) throws IOException {
    switch (subTag) {
      case HeapTag.INSTANCE_DUMP -> {
        reader.readId(); // object ID
        reader.readI4(); // stack trace
        reader.readId(); // class ID
        int dataSize = reader.readI4();
        reader.skip(dataSize);
      }
      case HeapTag.OBJ_ARRAY_DUMP -> {
        reader.readId(); // object ID
        reader.readI4(); // stack trace
        int length = reader.readI4();
        reader.readId(); // array class ID
        reader.skip((long) length * reader.getIdSize());
      }
      case HeapTag.PRIM_ARRAY_DUMP -> {
        reader.readId(); // object ID
        reader.readI4(); // stack trace
        int length = reader.readI4();
        int elemType = reader.readU1();
        int elemSize = BasicType.sizeOf(elemType, reader.getIdSize());
        reader.skip((long) length * elemSize);
      }
      default -> skipGcRoot(subTag);
    }
  }

  /** Pass 2: Build indexes using address-to-ID mapping. */
  private void buildIndexes(HeapDumpParser.ProgressCallback progressCallback) throws IOException {
    try (IndexWriter writer = new IndexWriter(indexDir)) {
      // Map for class addresses -> 32-bit class IDs
      Long2IntOpenHashMap classIdMap = new Long2IntOpenHashMap();
      classIdMap.defaultReturnValue(-1);

      // Collect object entries and GC roots during Pass 2
      List<ObjectEntry> objectEntries = new ArrayList<>();
      List<GcRootData> gcRootDataList = new ArrayList<>();

      // Accumulate class-to-instances mapping for class-instances index
      Map<Integer, List<Integer>> classToInstances = new HashMap<>();

      reader.reset();

      while (reader.hasMoreRecords()) {
        RecordHeader header = reader.readRecordHeader();
        if (header == null) break;

        switch (header.tag()) {
          case HprofTag.HEAP_DUMP, HprofTag.HEAP_DUMP_SEGMENT ->
              buildIndexFromHeapDump(
                  header, objectEntries, classIdMap, gcRootDataList, classToInstances);
          default -> reader.skipRecordBody(header);
        }
      }

      // Report Pass 2 sub-phase progress
      if (progressCallback != null) {
        progressCallback.onProgress(0.55, "Pass 2/2: Sorting entries");
      }

      // Sort object entries by ID (required for ObjectIndexReader's offset calculation)
      objectEntries.sort(java.util.Comparator.comparingInt(e -> e.objectId32));

      if (progressCallback != null) {
        progressCallback.onProgress(0.60, "Pass 2/2: Writing object index");
      }

      // Write sorted entries to objects.idx
      // Note: objectEntries includes both regular objects AND class objects (for GC root support)
      writer.beginObjectsIndex(objectEntries.size());
      int progressInterval = Math.max(1, objectEntries.size() / 100); // Report every 1%
      for (int i = 0; i < objectEntries.size(); i++) {
        ObjectEntry entry = objectEntries.get(i);
        writer.writeObjectEntry(
            entry.objectId32,
            entry.fileOffset,
            entry.dataSize,
            entry.classId,
            entry.arrayLength,
            entry.flags,
            entry.elementType);

        // Report progress periodically (60-85% of total)
        if (progressCallback != null && i % progressInterval == 0) {
          double entryProgress = (double) i / objectEntries.size();
          progressCallback.onProgress(
              0.60 + entryProgress * 0.25, "Pass 2/2: Writing object index");
        }
      }
      writer.finishObjectsIndex();

      if (progressCallback != null) {
        progressCallback.onProgress(0.85, "Pass 2/2: Writing class map");
      }

      // Write class ID mapping index
      writer.beginClassMapIndex(classIdMap.size());
      for (var entry : classIdMap.long2IntEntrySet()) {
        int classId32 = entry.getIntValue();
        long classAddress64 = entry.getLongKey();
        writer.writeClassMapEntry(classId32, classAddress64);
      }
      writer.finishClassMapIndex();

      if (progressCallback != null) {
        progressCallback.onProgress(0.87, "Pass 2/2: Writing object address map");
      }

      // Write object address mapping index (enables skipping Pass 1 on reopening)
      writer.beginObjectMapIndex(id32ToAddress.size());
      for (var entry : id32ToAddress.int2LongEntrySet()) {
        int objectId32 = entry.getIntKey();
        long objectAddress64 = entry.getLongValue();
        writer.writeObjectMapEntry(objectId32, objectAddress64);
      }
      writer.finishObjectMapIndex();

      if (progressCallback != null) {
        progressCallback.onProgress(0.90, "Pass 2/2: Writing GC roots");
      }

      // Write GC roots index - only count valid entries
      int validGcRootCount = 0;
      for (GcRootData gcRoot : gcRootDataList) {
        int objectId32 = addressToId32.get(gcRoot.objectAddress);
        if (objectId32 != -1) {
          validGcRootCount++;
        }
      }

      writer.beginGcRootsIndex(validGcRootCount);
      for (GcRootData gcRoot : gcRootDataList) {
        int objectId32 = addressToId32.get(gcRoot.objectAddress);
        if (objectId32 != -1) {
          writer.writeGcRootEntry(
              (byte) gcRoot.type.ordinal(), objectId32, gcRoot.threadSerial, gcRoot.frameNumber);
        }
      }
      writer.finishGcRootsIndex();

      LOG.debug(
          "Persisted {} GC roots to index ({}  total collected)",
          validGcRootCount,
          gcRootDataList.size());

      if (progressCallback != null) {
        progressCallback.onProgress(0.93, "Pass 2/2: Writing class instances index (data)");
      }

      // Write class instances indexes
      // Step 1: Write data file first (sequential instance IDs)
      long totalInstances = objectEntries.size();
      writer.beginClassInstancesDataIndex(totalInstances);

      // Track where each class's instances start in the data file
      Map<Integer, Long> classOffsets = new HashMap<>();
      long currentOffset = 0;

      // Determine max class ID to iterate sequentially
      int maxClassId =
          classToInstances.keySet().stream().mapToInt(Integer::intValue).max().orElse(-1);

      for (int classId = 0; classId <= maxClassId; classId++) {
        List<Integer> instances = classToInstances.get(classId);
        if (instances == null) {
          instances = List.of(); // Empty list for classes with no instances
        }

        classOffsets.put(classId, currentOffset);

        // Write instance IDs sequentially
        for (int instanceId : instances) {
          writer.writeInstanceId(instanceId);
        }

        currentOffset += instances.size();
      }
      writer.finishClassInstancesDataIndex();

      if (progressCallback != null) {
        progressCallback.onProgress(0.96, "Pass 2/2: Writing class instances index (offset)");
      }

      // Step 2: Write offset file (class ID → data location)
      int classCount = maxClassId + 1;
      writer.beginClassInstancesOffsetIndex(classCount);
      for (int classId = 0; classId < classCount; classId++) {
        long offset = classOffsets.getOrDefault(classId, 0L);
        int count = classToInstances.getOrDefault(classId, List.of()).size();
        writer.writeClassInstancesOffsetEntry(classId, offset, count);
      }
      writer.finishClassInstancesOffsetIndex();

      LOG.debug(
          "Persisted class instances index: {} classes, {} total instances",
          classCount,
          totalInstances);

      if (progressCallback != null) {
        progressCallback.onProgress(1.0, "Pass 2/2: Complete");
      }
    }
  }

  /**
   * Loads class ID mapping from classmap.idx to enable reverse lookup. Creates mapping from 32-bit
   * class IDs to 64-bit class addresses.
   */
  private void loadClassIdMapping() throws IOException {
    Path classmapFile = indexDir.resolve(IndexFormat.CLASSMAP_INDEX_NAME);
    if (!Files.exists(classmapFile)) {
      throw new IOException("Class mapping index not found: " + classmapFile);
    }

    classId32ToAddress = new Int2LongOpenHashMap();
    classId32ToAddress.defaultReturnValue(-1L);

    classAddressToId32 = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
    classAddressToId32.defaultReturnValue(-1);

    // Initialize classAddresses if not already (happens when loading from existing indexes)
    if (classAddresses == null) {
      classAddresses = new LongOpenHashSet();
    }

    try (var channel =
        java.nio.channels.FileChannel.open(classmapFile, java.nio.file.StandardOpenOption.READ)) {
      var buffer = channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, channel.size());

      // Read header
      int magic = buffer.getInt();
      if (magic != IndexFormat.CLASSMAP_INDEX_MAGIC) {
        throw new IOException("Invalid classmap.idx magic number: " + Integer.toHexString(magic));
      }

      int version = buffer.getInt();
      if (version != IndexFormat.FORMAT_VERSION) {
        throw new IOException("Unsupported classmap.idx version: " + version);
      }

      long entryCount = buffer.getLong();
      buffer.getInt(); // skip flags

      // Read class mappings
      for (int i = 0; i < entryCount; i++) {
        int classId32 = buffer.getInt();
        long classAddress64 = buffer.getLong();
        classId32ToAddress.put(classId32, classAddress64);
        classAddressToId32.put(classAddress64, classId32); // Populate reverse map
        classAddresses.add(classAddress64);
      }

      // Adjust objectCount: total addresses minus class addresses
      if (id32ToAddress != null) {
        objectCount = id32ToAddress.size() - classAddresses.size();
      }

      LOG.debug("Loaded {} class ID mappings", entryCount);
    }
  }

  /**
   * Loads GC roots from gcroots.idx. Creates GcRootImpl objects from the persisted GC root data.
   */
  private void loadGcRoots() throws IOException {
    Path gcrootsFile = indexDir.resolve(IndexFormat.GCROOTS_INDEX_NAME);
    if (!Files.exists(gcrootsFile)) {
      LOG.debug("No GC roots index found, skipping");
      return;
    }

    try (var channel =
        java.nio.channels.FileChannel.open(gcrootsFile, java.nio.file.StandardOpenOption.READ)) {
      var buffer = channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, channel.size());

      // Read header
      int magic = buffer.getInt();
      if (magic != IndexFormat.GCROOTS_INDEX_MAGIC) {
        throw new IOException("Invalid gcroots.idx magic number: " + Integer.toHexString(magic));
      }

      int version = buffer.getInt();
      if (version != IndexFormat.FORMAT_VERSION) {
        throw new IOException("Unsupported gcroots.idx version: " + version);
      }

      long entryCount = buffer.getLong();
      buffer.getInt(); // skip flags

      // Read GC roots
      GcRoot.Type[] gcRootTypes = GcRoot.Type.values();
      for (int i = 0; i < entryCount; i++) {
        byte typeOrdinal = buffer.get();
        int objectId32 = buffer.getInt();
        int threadSerial = buffer.getInt();
        int frameNumber = buffer.getInt();

        // Convert 32-bit ID back to 64-bit address using reverse mapping
        long objectAddress = id32ToAddress.get(objectId32);

        if (objectAddress != -1) {
          int ord = typeOrdinal & 0xFF;
          if (ord >= gcRootTypes.length) {
            LOG.warn("Unknown GC root type ordinal {} in index, skipping", ord);
            continue;
          }
          GcRoot.Type type = gcRootTypes[ord];
          gcRoots.add(new GcRootImpl(type, objectAddress, threadSerial, frameNumber, this));
        }
      }

      LOG.debug("Loaded {} GC roots from index", entryCount);
    }
  }

  private void buildIndexFromHeapDump(
      RecordHeader header,
      List<ObjectEntry> objectEntries,
      Long2IntOpenHashMap classIdMap,
      List<GcRootData> gcRootDataList,
      Map<Integer, List<Integer>> classToInstances)
      throws IOException {
    long endPos = header.bodyPosition() + header.length();

    while (reader.position() < endPos) {
      int subTag = reader.readU1();

      switch (subTag) {
        case HeapTag.INSTANCE_DUMP -> {
          long objAddress = reader.readId();
          reader.readI4(); // stack trace
          long classAddress = reader.readId();
          int dataSize = reader.readI4();
          long fileOffset = reader.position();
          reader.skip(dataSize);

          int objectId32 = addressToId32.get(objAddress);
          int classId = getOrCreateClassId(classAddress, classIdMap);

          objectEntries.add(
              new ObjectEntry(objectId32, fileOffset, dataSize, classId, -1, (byte) 0, (byte) 0));

          // Track class-to-instances mapping
          classToInstances.computeIfAbsent(classId, k -> new ArrayList<>()).add(objectId32);
        }
        case HeapTag.OBJ_ARRAY_DUMP -> {
          long objAddress = reader.readId();
          reader.readI4(); // stack trace
          int length = reader.readI4();
          long arrayClassAddress = reader.readId();
          long fileOffset = reader.position();
          long dataSizeLong = (long) length * reader.getIdSize();
          int dataSize = dataSizeLong > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) dataSizeLong;
          reader.skip(dataSizeLong);

          int objectId32 = addressToId32.get(objAddress);
          int classId = getOrCreateClassId(arrayClassAddress, classIdMap);

          objectEntries.add(
              new ObjectEntry(
                  objectId32,
                  fileOffset,
                  dataSize,
                  classId,
                  length,
                  IndexFormat.FLAG_IS_OBJECT_ARRAY,
                  (byte) 0));

          // Track class-to-instances mapping
          classToInstances.computeIfAbsent(classId, k -> new ArrayList<>()).add(objectId32);
        }
        case HeapTag.PRIM_ARRAY_DUMP -> {
          long objAddress = reader.readId();
          reader.readI4(); // stack trace
          int length = reader.readI4();
          int elemType = reader.readU1();
          int elemSize = BasicType.sizeOf(elemType, reader.getIdSize());
          long fileOffset = reader.position();
          long dataSizeLong = (long) length * elemSize;
          int dataSize = dataSizeLong > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) dataSizeLong;
          reader.skip(dataSizeLong);

          int objectId32 = addressToId32.get(objAddress);

          objectEntries.add(
              new ObjectEntry(
                  objectId32,
                  fileOffset,
                  dataSize,
                  -1,
                  length,
                  IndexFormat.FLAG_IS_PRIMITIVE_ARRAY,
                  (byte) elemType));
        }
        case HeapTag.CLASS_DUMP -> {
          // Collect minimal entry for class object (for GC root support)
          long classAddress = reader.readId();
          int objectId32 = addressToId32.get(classAddress);
          int classId = getOrCreateClassId(classAddress, classIdMap);

          // Skip the rest of CLASS_DUMP (we already parsed it in in-memory pass)
          reader.readI4(); // stack trace
          reader.readId(); // super class
          reader.readId(); // class loader
          reader.readId(); // signers
          reader.readId(); // protection domain
          reader.readId(); // reserved
          reader.readId(); // reserved
          reader.readI4(); // instance size
          // Skip constant pool
          int cpSize = reader.readU2();
          for (int i = 0; i < cpSize; i++) {
            reader.readU2();
            int type = reader.readU1();
            reader.readValue(type);
          }
          // Skip static fields
          int staticCount = reader.readU2();
          for (int i = 0; i < staticCount; i++) {
            reader.readId();
            int type = reader.readU1();
            reader.readValue(type);
          }
          // Skip instance fields
          int fieldCount = reader.readU2();
          for (int i = 0; i < fieldCount; i++) {
            reader.readId();
            reader.readU1();
          }

          // Add minimal entry (fileOffset=0, dataSize=0 for classes)
          objectEntries.add(new ObjectEntry(objectId32, 0, 0, classId, -1, (byte) 0, (byte) 0));

          // Track class-to-instances mapping (class object is an instance of itself conceptually)
          classToInstances.computeIfAbsent(classId, k -> new ArrayList<>()).add(objectId32);
        }
        default -> collectGcRoot(subTag, gcRootDataList);
      }
    }
  }

  private int getOrCreateClassId(long classAddress, Long2IntOpenHashMap classIdMap) {
    int classId = classIdMap.get(classAddress);
    if (classId == -1) {
      classId = classIdMap.size();
      classIdMap.put(classAddress, classId);
    }
    return classId;
  }

  /** Skip GC root during Pass 1 (only collecting object addresses). */
  private void skipGcRoot(int subTag) throws IOException {
    switch (subTag) {
      case HeapTag.ROOT_UNKNOWN, HeapTag.ROOT_STICKY_CLASS, HeapTag.ROOT_MONITOR_USED ->
          reader.readId();
      case HeapTag.ROOT_JNI_GLOBAL -> {
        reader.readId();
        reader.readId();
      }
      case HeapTag.ROOT_JNI_LOCAL, HeapTag.ROOT_JAVA_FRAME, HeapTag.ROOT_JNI_MONITOR -> {
        reader.readId();
        reader.readI4();
        reader.readI4();
      }
      case HeapTag.ROOT_NATIVE_STACK, HeapTag.ROOT_THREAD_BLOCK, HeapTag.ROOT_DEBUGGER -> {
        reader.readId();
        reader.readI4();
      }
      case HeapTag.ROOT_THREAD_OBJ -> {
        reader.readId();
        reader.readI4();
        reader.readI4();
      }
      case HeapTag.ROOT_INTERNED_STRING,
          HeapTag.ROOT_FINALIZING,
          HeapTag.ROOT_VM_INTERNAL,
          HeapTag.ROOT_REFERENCE_CLEANUP,
          HeapTag.UNREACHABLE ->
          reader.readId();
      case HeapTag.HEAP_DUMP_INFO -> {
        reader.readI4();
        reader.readId();
      }
      default ->
          throw new IOException(
              "Unknown heap sub-tag 0x"
                  + Integer.toHexString(subTag)
                  + " during Pass 1 at position "
                  + reader.position()
                  + ". Cannot determine record size to skip.");
    }
  }

  /** Collect GC root during Pass 2 (building indexes). */
  private void collectGcRoot(int subTag, List<GcRootData> gcRootDataList) throws IOException {
    switch (subTag) {
      // Standard GC roots (HPROF 1.0.2)
      case HeapTag.ROOT_UNKNOWN -> {
        long objId = reader.readId();
        gcRootDataList.add(new GcRootData(GcRoot.Type.UNKNOWN, objId, -1, -1));
      }
      case HeapTag.ROOT_STICKY_CLASS -> {
        long objId = reader.readId();
        gcRootDataList.add(new GcRootData(GcRoot.Type.STICKY_CLASS, objId, -1, -1));
      }
      case HeapTag.ROOT_MONITOR_USED -> {
        long objId = reader.readId();
        gcRootDataList.add(new GcRootData(GcRoot.Type.MONITOR_USED, objId, -1, -1));
      }
      case HeapTag.ROOT_JNI_GLOBAL -> {
        long objId = reader.readId();
        reader.readId(); // JNI global ref ID (not used)
        gcRootDataList.add(new GcRootData(GcRoot.Type.JNI_GLOBAL, objId, -1, -1));
      }
      case HeapTag.ROOT_JNI_LOCAL -> {
        long objId = reader.readId();
        int threadSerial = reader.readI4();
        int frameNum = reader.readI4();
        gcRootDataList.add(new GcRootData(GcRoot.Type.JNI_LOCAL, objId, threadSerial, frameNum));
      }
      case HeapTag.ROOT_NATIVE_STACK -> {
        long objId = reader.readId();
        int threadSerial = reader.readI4();
        gcRootDataList.add(new GcRootData(GcRoot.Type.NATIVE_STACK, objId, threadSerial, -1));
      }
      case HeapTag.ROOT_THREAD_BLOCK -> {
        long objId = reader.readId();
        int threadSerial = reader.readI4();
        gcRootDataList.add(new GcRootData(GcRoot.Type.THREAD_BLOCK, objId, threadSerial, -1));
      }
      case HeapTag.ROOT_JAVA_FRAME -> {
        long objId = reader.readId();
        int threadSerial = reader.readI4();
        int frameNum = reader.readI4();
        gcRootDataList.add(new GcRootData(GcRoot.Type.JAVA_FRAME, objId, threadSerial, frameNum));
      }
      case HeapTag.ROOT_THREAD_OBJ -> {
        long objId = reader.readId();
        int threadSerial = reader.readI4();
        reader.readI4(); // stack trace serial (not used)
        gcRootDataList.add(new GcRootData(GcRoot.Type.THREAD_OBJ, objId, threadSerial, -1));
      }
      // Extended GC roots (HPROF 1.0.3 - Android/modern JDK) - skip for now
      case HeapTag.ROOT_INTERNED_STRING,
          HeapTag.ROOT_FINALIZING,
          HeapTag.ROOT_VM_INTERNAL,
          HeapTag.ROOT_REFERENCE_CLEANUP ->
          reader.readId();
      case HeapTag.ROOT_DEBUGGER -> {
        reader.readId();
        reader.readI4();
      }
      case HeapTag.ROOT_JNI_MONITOR -> {
        reader.readId();
        reader.readI4();
        reader.readI4();
      }
      case HeapTag.HEAP_DUMP_INFO -> {
        reader.readI4();
        reader.readId();
      }
      case HeapTag.UNREACHABLE -> reader.readId();
      default -> {
        // Unknown tag - can't continue safely!
        LOG.error(
            "Unknown heap sub-tag 0x{} at position {}. "
                + "Heap dump may be corrupted or use unsupported HPROF format. "
                + "Stopping parse to avoid data corruption.",
            Integer.toHexString(subTag),
            reader.position());
        throw new IOException(
            "Unsupported heap sub-tag: 0x"
                + Integer.toHexString(subTag)
                + " at position "
                + reader.position());
      }
    }
  }

  private void parseUtf8(RecordHeader header) {
    long id = reader.readId();
    long strLenLong = header.length() - reader.getIdSize();
    if (strLenLong < 0 || strLenLong > Integer.MAX_VALUE) {
      LOG.warn("Skipping malformed UTF-8 record: strLen={}", strLenLong);
      return;
    }
    byte[] bytes = new byte[(int) strLenLong];
    reader.readBytes(bytes);
    strings.put(id, new String(bytes, StandardCharsets.UTF_8));
  }

  private void parseLoadClass(RecordHeader header) {
    reader.readI4(); // class serial (unused)
    long classId = reader.readId();
    reader.readI4(); // stack trace serial (unused)
    long classNameId = reader.readId();

    String className = strings.get(classNameId);
    // Keep internal format as-is (e.g., "java/lang/Object" not "java.lang.Object")
    // This matches HPROF specification format

    HeapClassImpl cls = new HeapClassImpl(classId, className, this);
    classesById.put(classId, cls);
    if (className != null) {
      classesByName.put(className, cls);
    }
  }

  private void parseHeapDump(RecordHeader header) {
    long endPos = header.bodyPosition() + header.length();

    while (reader.position() < endPos) {
      int subTag = reader.readU1();

      switch (subTag) {
        case HeapTag.ROOT_UNKNOWN -> parseGcRoot(GcRoot.Type.UNKNOWN);
        case HeapTag.ROOT_JNI_GLOBAL -> parseGcRootJniGlobal();
        case HeapTag.ROOT_JNI_LOCAL -> parseGcRootJniLocal();
        case HeapTag.ROOT_JAVA_FRAME -> parseGcRootJavaFrame();
        case HeapTag.ROOT_NATIVE_STACK -> parseGcRootNativeStack();
        case HeapTag.ROOT_STICKY_CLASS -> parseGcRoot(GcRoot.Type.STICKY_CLASS);
        case HeapTag.ROOT_THREAD_BLOCK -> parseGcRootThreadBlock();
        case HeapTag.ROOT_MONITOR_USED -> parseGcRoot(GcRoot.Type.MONITOR_USED);
        case HeapTag.ROOT_THREAD_OBJ -> parseGcRootThreadObj();
        case HeapTag.CLASS_DUMP -> parseClassDump();
        case HeapTag.INSTANCE_DUMP -> parseInstanceDump();
        case HeapTag.OBJ_ARRAY_DUMP -> parseObjArrayDump();
        case HeapTag.PRIM_ARRAY_DUMP -> parsePrimArrayDump();
        default -> {
          LOG.warn("Unknown heap dump sub-tag: 0x{}", Integer.toHexString(subTag));
          return; // Can't continue without knowing record size
        }
      }
    }
  }

  private void parseGcRoot(GcRoot.Type type) {
    long objId = reader.readId();
    gcRoots.add(new GcRootImpl(type, objId, -1, -1, this));
  }

  private void parseGcRootJniGlobal() {
    long objId = reader.readId();
    reader.readId(); // JNI global ref ID (ignored)
    gcRoots.add(new GcRootImpl(GcRoot.Type.JNI_GLOBAL, objId, -1, -1, this));
  }

  private void parseGcRootJniLocal() {
    long objId = reader.readId();
    int threadSerial = reader.readI4();
    int frameNum = reader.readI4();
    gcRoots.add(new GcRootImpl(GcRoot.Type.JNI_LOCAL, objId, threadSerial, frameNum, this));
  }

  private void parseGcRootJavaFrame() {
    long objId = reader.readId();
    int threadSerial = reader.readI4();
    int frameNum = reader.readI4();
    gcRoots.add(new GcRootImpl(GcRoot.Type.JAVA_FRAME, objId, threadSerial, frameNum, this));
  }

  private void parseGcRootNativeStack() {
    long objId = reader.readId();
    int threadSerial = reader.readI4();
    gcRoots.add(new GcRootImpl(GcRoot.Type.NATIVE_STACK, objId, threadSerial, -1, this));
  }

  private void parseGcRootThreadBlock() {
    long objId = reader.readId();
    int threadSerial = reader.readI4();
    gcRoots.add(new GcRootImpl(GcRoot.Type.THREAD_BLOCK, objId, threadSerial, -1, this));
  }

  private void parseGcRootThreadObj() {
    long objId = reader.readId();
    int threadSerial = reader.readI4();
    reader.readI4(); // stack trace serial (unused)
    gcRoots.add(new GcRootImpl(GcRoot.Type.THREAD_OBJ, objId, threadSerial, -1, this));
  }

  private void parseClassDump() {
    long classId = reader.readId();
    reader.readI4(); // stack trace serial (unused)
    long superClassId = reader.readId();
    long classLoaderId = reader.readId();
    reader.readId(); // signers (unused)
    reader.readId(); // protection domain (unused)
    reader.readId(); // reserved
    reader.readId(); // reserved
    int instanceSize = reader.readI4();

    HeapClassImpl cls = classesById.get(classId);
    if (cls == null) {
      // Class doesn't have a LOAD_CLASS record - create it with synthetic name
      String className = "Class@0x" + Long.toHexString(classId);
      cls = new HeapClassImpl(classId, className, this);
      classesById.put(classId, cls);
      classesByName.put(className, cls);
    }
    cls.setSuperClassId(superClassId);
    cls.setClassLoaderId(classLoaderId);
    cls.setInstanceSize(instanceSize);

    // Constant pool
    int cpSize = reader.readU2();
    for (int i = 0; i < cpSize; i++) {
      reader.readU2(); // constant pool index (unused)
      int type = reader.readU1();
      reader.readValue(type); // Skip value
    }

    // Static fields
    int staticCount = reader.readU2();
    List<HeapFieldImpl> staticFields = new ArrayList<>(staticCount);
    for (int i = 0; i < staticCount; i++) {
      long nameId = reader.readId();
      int type = reader.readU1();
      Object value = reader.readValue(type);
      String name = strings.get(nameId);
      staticFields.add(new HeapFieldImpl(name, type, true, cls, value));
    }
    cls.setStaticFields(staticFields);

    // Instance fields
    int fieldCount = reader.readU2();
    List<HeapFieldImpl> instanceFields = new ArrayList<>(fieldCount);
    for (int i = 0; i < fieldCount; i++) {
      long nameId = reader.readId();
      int type = reader.readU1();
      String name = strings.get(nameId);
      instanceFields.add(new HeapFieldImpl(name, type, false, cls, null));
    }
    cls.setInstanceFields(instanceFields);
  }

  private void parseInstanceDump() {
    long objId = reader.readId();
    reader.readI4(); // stack trace serial (unused)
    long classId = reader.readId();
    int dataSize = reader.readI4();

    // Store position for lazy field reading
    long dataPos = reader.position();
    reader.skip(dataSize);

    HeapClassImpl cls = classesById.get(classId);
    HeapObjectImpl obj = new HeapObjectImpl(objId, cls, dataPos, dataSize, this);
    cacheObject(objId, obj);
    objectCount++;

    int shallowSize = shallowSize(false, false, reader.getIdSize(), dataSize);
    totalHeapSize += exactShallowSize(false, false, reader.getIdSize(), dataSize);
    obj.setShallowSize(shallowSize);

    // Eagerly extract references for small objects (adaptive optimization)
    if (dataSize < 256) {
      obj.extractOutboundReferences(reader);
    }

    if (cls != null) {
      cls.incrementInstanceCount();
    }
  }

  private void parseObjArrayDump() {
    long objId = reader.readId();
    reader.readI4(); // stack trace serial (unused)
    int length = reader.readI4();
    long arrayClassId = reader.readId();

    long dataPos = reader.position();
    long dataSizeLong = (long) length * reader.getIdSize();
    int dataSize = dataSizeLong > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) dataSizeLong;
    reader.skip(dataSizeLong);

    HeapClassImpl cls = classesById.get(arrayClassId);
    HeapObjectImpl obj = new HeapObjectImpl(objId, cls, dataPos, dataSize, this);
    obj.setArrayLength(length);
    obj.setObjectArray(true);
    cacheObject(objId, obj);
    objectCount++;

    int shallowSize = shallowSize(true, false, reader.getIdSize(), dataSizeLong);
    totalHeapSize += exactShallowSize(true, false, reader.getIdSize(), dataSizeLong);
    obj.setShallowSize(shallowSize);

    // Eagerly extract array references (cheap - contiguous block)
    obj.extractOutboundReferences(reader);

    if (cls != null) {
      cls.incrementInstanceCount();
    }
  }

  private void parsePrimArrayDump() {
    long objId = reader.readId();
    reader.readI4(); // stack trace serial (unused)
    int length = reader.readI4();
    int elemType = reader.readU1();

    int elemSize = BasicType.sizeOf(elemType, reader.getIdSize());
    long dataPos = reader.position();
    long dataSizeLong = (long) length * elemSize;
    int dataSize = dataSizeLong > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) dataSizeLong;
    reader.skip(dataSizeLong);

    // Create synthetic class name for primitive arrays
    HeapClassImpl cls = primitiveArrayClass(elemType);

    HeapObjectImpl obj = new HeapObjectImpl(objId, cls, dataPos, dataSize, this);
    obj.setArrayLength(length);
    obj.setPrimitiveArrayType(elemType);
    cacheObject(objId, obj);
    objectCount++;

    int shallowSize = shallowSize(false, true, reader.getIdSize(), dataSizeLong);
    totalHeapSize += exactShallowSize(false, true, reader.getIdSize(), dataSizeLong);
    obj.setShallowSize(shallowSize);

    cls.incrementInstanceCount();
  }

  // === Package-private accessors for implementation classes ===

  HprofReader getReader() {
    return reader;
  }

  /**
   * Returns a thread-local view of the HPROF reader. Each thread gets its own independent position
   * state backed by a slice of the same memory-mapped buffer, so reads from multiple threads never
   * interfere — no locking required.
   */
  HprofReader getThreadLocalReader() {
    if (closed) {
      return reader.createView();
    }
    ReaderSlot slot = threadLocalReader.get();
    if (slot == null) {
      slot = new ReaderSlot();
      synchronized (readerSlots) {
        if (closed) {
          return reader.createView();
        }
        // a dead thread's entry is gone with it; without pruning, a dump open for hours would keep
        // one slot, and its view, per thread of the server's pool that ever read it
        readerSlots.removeIf(ReaderSlot::orphaned);
        readerSlots.add(slot);
      }
      threadLocalReader.set(slot);
    }
    HprofReader view = slot.view;
    if (view == null) {
      view = reader.createView();
      slot.view = view;
      // close() sets closed before it empties the slots; one of the two sees the other's write
      if (closed) {
        slot.view = null;
      }
    }
    return view;
  }

  /**
   * Each thread's view of the mapped buffer. A {@code ThreadLocalMap} keeps an entry's value
   * reachable until its thread exits, and {@link #close()} can remove only the closing thread's
   * entry, so the entry holds a {@link ReaderSlot} that {@link #close()} empties: otherwise a
   * thread that read this dump keeps the file mapped, and on Windows undeletable, for as long as it
   * lives (#227).
   */
  private final ThreadLocal<ReaderSlot> threadLocalReader = new ThreadLocal<>();

  /** The slots handed out by {@link #getThreadLocalReader()}; guarded by itself. */
  private final List<ReaderSlot> readerSlots = new ArrayList<>();

  /** How many threads' views this dump holds; for tests. */
  int readerSlotCount() {
    synchronized (readerSlots) {
      return readerSlots.size();
    }
  }

  private static final class ReaderSlot {
    volatile HprofReader view;
    final WeakReference<Thread> owner = new WeakReference<>(Thread.currentThread());

    /** Whether the thread this slot belongs to has exited, taking its entry with it. */
    boolean orphaned() {
      Thread thread = owner.get();
      return thread == null || !thread.isAlive();
    }
  }

  String getString(long id) {
    return strings.get(id);
  }

  HeapClassImpl getClassByIdInternal(long id) {
    return classesById.get(id);
  }

  HeapObjectImpl getObjectByIdInternal(long id) {
    // In-memory mode: lookup in map
    if (objectIndexReader == null) {
      return getCachedObject(id);
    }

    // Indexed mode: lazy load from index
    int id32 = addressToId32.get(id);
    if (id32 == -1) {
      return null; // Object not found
    }

    // Check if already loaded in cache
    HeapObjectImpl cached = getCachedObject(id);
    if (cached != null) {
      return cached;
    }

    // Load from index
    try {
      ObjectIndexReader.ObjectMetadata meta = objectIndexReader.readObject(id32);

      HeapClassImpl cls;

      // Special handling for primitive arrays (classId == -1)
      if (meta.classId == -1 && meta.isPrimitiveArray()) {
        // Create synthetic class name for primitive array
        cls = primitiveArrayClass(meta.elementType);
      } else {
        // Regular object or object array - lookup class by address
        long classAddress64 = classId32ToAddress.get(meta.classId);
        if (classAddress64 == -1) {
          throw new IOException("Unknown class ID: " + meta.classId);
        }
        cls = getClassByIdInternal(classAddress64);
      }

      // Create object with lazy loading support
      HeapObjectImpl obj = new HeapObjectImpl(id, cls, meta.fileOffset, meta.dataSize, this);

      // Compute shallowSize including object header overhead, matching in-memory mode formulas
      int shallowSize =
          shallowSize(
              meta.isObjectArray(),
              meta.isPrimitiveArray(),
              reader.getIdSize(),
              exactDataSize(meta, reader.getIdSize()));
      obj.setShallowSize(shallowSize);

      if (meta.isArray()) {
        obj.setArrayLength(meta.arrayLength);
        if (meta.isObjectArray()) {
          obj.setObjectArray(true);
        } else if (meta.isPrimitiveArray()) {
          // Apply primitive type from index
          obj.setPrimitiveArrayType(meta.elementType);
        }
      }

      // Load retained size from persistent index if available (or the exact sizes the full
      // dominator tree kept in heap when retained.idx could not be replaced)
      long[] heapSizes = heapRetainedSizes;
      if (heapSizes != null && id32 < heapSizes.length) {
        obj.setRetainedSize(heapSizes[id32]);
      } else if (retainedSizeReader != null) {
        try {
          long retainedSize = retainedSizeReader.getRetainedSize(id32);
          obj.setRetainedSize(retainedSize);
        } catch (IllegalArgumentException e) {
          // Object ID out of range in retained index - this can happen if index is stale
          LOG.warn("Retained size not found for object id32={}", id32);
        }
      }

      // Cache for future lookups (bounded LRU cache in indexed mode)
      cacheObject(id, obj);

      return obj;
    } catch (Exception e) {
      LOG.error("Failed to load object from index: id={}, id32={}", id, id32, e);
      return null;
    }
  }

  // === HeapDump interface implementation ===

  @Override
  public Path getPath() {
    return path;
  }

  @Override
  public long getTimestamp() {
    return reader.getTimestamp();
  }

  @Override
  public String getFormatVersion() {
    return reader.getFormatVersion();
  }

  @Override
  public int getIdSize() {
    return reader.getIdSize();
  }

  @Override
  public Collection<HeapClass> getClasses() {
    return Collections.unmodifiableCollection(classesById.values());
  }

  @Override
  public Optional<HeapClass> getClassById(long id) {
    return Optional.ofNullable(classesById.get(id));
  }

  @Override
  public Optional<HeapClass> getClassByName(String name) {
    return Optional.ofNullable(classesByName.get(name));
  }

  @Override
  public Stream<HeapClass> findClasses(Predicate<HeapClass> predicate) {
    return classesById.values().stream().map(c -> (HeapClass) c).filter(predicate);
  }

  @Override
  public Stream<HeapObject> getObjects() {
    // In indexed mode, iterate through all object addresses and lazy-load
    // Filter out class objects (classes are accessed via getClasses(), not getObjects())
    if (objectIndexReader != null) {
      // Use primitive LongStream via fastutil spliterator to avoid boxing 114M Long objects
      return StreamSupport.longStream(addressToId32.keySet().spliterator(), false)
          .filter(addr -> !classAddresses.contains(addr)) // Exclude class objects
          .mapToObj(this::getObjectByIdInternal)
          .filter(Objects::nonNull)
          .map(o -> (HeapObject) o);
    }
    // In-memory mode: return all cached objects
    return getCachedObjects().stream().map(o -> (HeapObject) o);
  }

  @Override
  public Optional<HeapObject> getObjectById(long id) {
    // In indexed mode, use lazy-loading mechanism
    if (objectIndexReader != null) {
      return Optional.ofNullable(getObjectByIdInternal(id));
    }
    // In-memory mode: direct cache lookup
    return Optional.ofNullable(getCachedObject(id));
  }

  /**
   * Approximate shallow size of an object, the same in both parsing modes: header estimate plus
   * field or element bytes. The one formula for in-memory parsing, indexed materialization and the
   * heap total. Exact: an array's data can exceed {@code Integer.MAX_VALUE} bytes (#262).
   */
  static long exactShallowSize(
      boolean objectArray, boolean primitiveArray, int idSize, long dataSize) {
    if (objectArray) {
      return idSize * 2L + 12 + dataSize;
    }
    if (primitiveArray) {
      return idSize + 12L + dataSize;
    }
    return idSize * 2L + 8 + dataSize;
  }

  /**
   * {@link #exactShallowSize} as {@link io.jafar.hdump.api.HeapObject#getShallowSize()} reports it:
   * capped at {@code Integer.MAX_VALUE} rather than wrapped to a negative number (#262).
   */
  static int shallowSize(boolean objectArray, boolean primitiveArray, int idSize, long dataSize) {
    return (int)
        Math.min(
            Integer.MAX_VALUE, exactShallowSize(objectArray, primitiveArray, idSize, dataSize));
  }

  /**
   * An indexed object's exact data size. The index stores it as an {@code int}, capped at {@code
   * Integer.MAX_VALUE}; an array's is recomputed from its length and element size.
   */
  static long exactDataSize(ObjectIndexReader.ObjectMetadata meta, int idSize) {
    if (meta.isObjectArray() && meta.arrayLength >= 0) {
      return (long) meta.arrayLength * idSize;
    }
    if (meta.isPrimitiveArray() && meta.arrayLength >= 0) {
      return (long) meta.arrayLength * BasicType.sizeOf(meta.elementType, idSize);
    }
    return meta.dataSize;
  }

  /** True for the primitive array class names {@code [Z [C [F [D [B [S [I [J}. */
  static boolean isPrimitiveArrayClassName(String name) {
    return name != null
        && name.length() == 2
        && name.charAt(0) == '['
        && "ZCFDBSIJ".indexOf(name.charAt(1)) >= 0;
  }

  /**
   * The class for primitive arrays of {@code elemType} ({@code [B}, {@code [I}, ...), created if
   * absent.
   */
  private HeapClassImpl primitiveArrayClass(int elemType) {
    String arrayClassName = primitiveArrayClassName(elemType);
    HeapClassImpl cls = classesByName.get(arrayClassName);
    if (cls == null) {
      // Create synthetic class for primitive array
      cls = new HeapClassImpl(0, arrayClassName, this);
      cls.setPrimitiveArrayType(elemType);
      classesByName.put(arrayClassName, cls);
    }
    return cls;
  }

  /**
   * INDEXED mode only: sets {@link HeapClass#getInstanceCount()} for every class and {@link
   * #getTotalHeapSize()}, which the single-pass parser accumulates as it reads objects and the
   * two-pass parser never set (every class reported 0 instances, the heap 0 bytes, in INDEXED mode,
   * the AUTO choice for dumps over 2 GB).
   *
   * <p>One sequential pass over the object index. Entries with file offset 0 are class objects
   * (pass 2 files each class's own class object under that class) and are skipped. Primitive arrays
   * carry class id -1 and are counted under their {@code [B}/{@code [I}/... class by element type.
   */
  private void loadInstanceCounts() {
    if (classAddressToId32 == null || objectIndexReader == null) {
      return;
    }
    it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap counts =
        new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap();
    int[] primitiveCounts = new int[16];
    long heapSize = 0;
    int idSize = reader.getIdSize();
    int entries = objectIndexReader.getEntryCount();
    for (int i = 0; i < entries; i++) {
      ObjectIndexReader.ObjectMetadata meta = objectIndexReader.readObject(i);
      if (meta == null || meta.fileOffset == 0) {
        continue; // a class object's own entry
      }
      heapSize +=
          exactShallowSize(
              meta.isObjectArray(), meta.isPrimitiveArray(), idSize, exactDataSize(meta, idSize));
      if (meta.classId == -1 && meta.isPrimitiveArray()) {
        int t = meta.elementType;
        if (t >= 0 && t < primitiveCounts.length) {
          primitiveCounts[t]++;
        }
      } else {
        counts.addTo(meta.classId, 1);
      }
    }
    for (HeapClassImpl cls : classesById.values()) {
      int classId32 = classAddressToId32.get(cls.getId());
      cls.setInstanceCount(classId32 >= 0 ? counts.get(classId32) : 0);
    }
    for (int t = 0; t < primitiveCounts.length; t++) {
      if (primitiveCounts[t] > 0) {
        primitiveArrayClass(t).setInstanceCount(primitiveCounts[t]);
      }
    }
    totalHeapSize = heapSize;
  }

  @Override
  public Stream<HeapObject> getObjectsOfClass(HeapClass cls) {
    return getObjects().filter(o -> o.getHeapClass() == cls);
  }

  /**
   * Fast path for getting objects of a specific class using the class-instances index.
   *
   * <p>This method directly enumerates instances from the class-instances index instead of scanning
   * all objects. This provides 10-60x speedup for type-filtered queries on large heaps.
   *
   * <p>Falls back to full scan if index is not available.
   *
   * @param classId32 32-bit class ID
   * @return stream of heap objects belonging to this class
   */
  public Stream<HeapObject> getObjectsOfClassFast(int classId32) {
    // If class-instances index is not available, fall back to full scan
    if (classInstancesOffsetReader == null || classInstancesDataReader == null) {
      // Need to map classId32 back to class address for filtering
      long classAddress = classId32ToAddress != null ? classId32ToAddress.get(classId32) : -1L;
      if (classAddress == -1L) {
        return Stream.empty(); // Invalid class ID
      }
      // Fall back to full scan with filtering
      return getObjects()
          .filter(
              o -> {
                HeapClass cls = o.getHeapClass();
                return cls != null && cls.getId() == classAddress;
              });
    }

    // Use index to directly enumerate instances
    var location = classInstancesOffsetReader.getInstancesLocation(classId32);
    if (location == null) {
      return Stream.empty(); // Class has no instances
    }

    // Stream instance IDs and load objects. The index also files the class's own class object
    // under the class (see the CLASS_DUMP case in pass 2); it is not an instance.
    long ownClassAddress = classId32ToAddress != null ? classId32ToAddress.get(classId32) : -1L;
    return classInstancesDataReader
        .readInstanceIds(location.dataFileOffset(), location.instanceCount())
        .mapToObj(
            objectId32 -> {
              // Map 32-bit ID back to 64-bit address
              long address = id32ToAddress.get(objectId32);
              if (address == -1 || address == ownClassAddress) {
                return null; // -1 should not happen (index corruption); the other is the class
              }
              return getObjectByIdInternal(address);
            })
        .filter(java.util.Objects::nonNull)
        .map(o -> (HeapObject) o);
  }

  /**
   * Fast path for getting objects of a specific class using the class-instances index.
   *
   * <p>This method directly enumerates instances from the class-instances index instead of scanning
   * all objects. This provides 10-60x speedup for type-filtered queries on large heaps.
   *
   * <p>Falls back to full scan if index is not available.
   *
   * @param cls the heap class to get instances for
   * @return stream of heap objects belonging to this class
   */
  @Override
  public Stream<HeapObject> getObjectsOfClassFast(HeapClass cls) {
    // Primitive arrays are not in the class-instances index (pass 2 files them under class id -1),
    // so the index lists only a primitive-array class's own class object: scan for them. Objects
    // of [B etc. share this HeapClass instance (primitiveArrayClass returns the one in
    // classesByName, which is the CLASS_DUMP's when the dump has one).
    if (isPrimitiveArrayClassName(cls.getName())) {
      return getObjects().filter(o -> o.getHeapClass() == cls);
    }

    // Look up 32-bit class ID from 64-bit address
    long classAddress = cls.getId();
    int classId32 = classAddressToId32 != null ? classAddressToId32.get(classAddress) : -1;

    if (classId32 == -1) {
      // Fall back to full scan if mapping not available
      return getObjects().filter(o -> o.getHeapClass() == cls);
    }

    return getObjectsOfClassFast(classId32);
  }

  /**
   * Checks if the class-instances index is available.
   *
   * @return true if class-instances index is loaded and can be used
   */
  @Override
  public boolean hasClassInstancesIndex() {
    return classInstancesOffsetReader != null && classInstancesDataReader != null;
  }

  @Override
  public Stream<HeapObject> findObjects(Predicate<HeapObject> predicate) {
    return getObjects().filter(predicate);
  }

  @Override
  public Collection<GcRoot> getGcRoots() {
    return Collections.unmodifiableCollection(gcRoots);
  }

  @Override
  public Stream<GcRoot> getGcRoots(GcRoot.Type type) {
    return gcRoots.stream().filter(r -> r.getType() == type).map(r -> (GcRoot) r);
  }

  @Override
  public int getClassCount() {
    return classesById.size();
  }

  @Override
  public int getObjectCount() {
    return objectCount;
  }

  // INDEXED mode: strong references by id32 on disk (built on first use, reused afterwards).
  // Own lock: the dump's monitor is held for whole retained-size computations.
  private volatile StrongRefsIndex strongRefsIndex;

  private final Object strongRefsLock = new Object();
  private boolean strongRefsUnavailable; // guarded by strongRefsLock

  /**
   * Set by {@link #close()}: no strong-refs index is built after it, and {@link
   * #getThreadLocalReader()} no longer caches views.
   */
  private volatile boolean closed;

  /**
   * INDEXED mode: the on-disk strong-reference graph, opened (or built, once per index directory:
   * about 8 bytes per object plus 4 per reference on disk, one pass over all objects) on first use;
   * null in IN_MEMORY mode, after close(), or when it cannot be written (read-only index directory,
   * disk full) — callers then decode references from the dump.
   */
  StrongRefsIndex strongRefsIndex() {
    StrongRefsIndex idx = strongRefsIndex;
    if (idx != null || objectIndexReader == null || closed) {
      return idx;
    }
    synchronized (strongRefsLock) {
      if (strongRefsIndex == null && !strongRefsUnavailable && !closed) {
        try {
          long t = System.currentTimeMillis();
          strongRefsIndex = StrongRefsIndex.openOrBuild(this, indexDir);
          LOG.debug("Strong-reference index ready in {} ms", System.currentTimeMillis() - t);
        } catch (IOException | RuntimeException e) {
          strongRefsUnavailable = true;
          LOG.warn(
              "Strong-reference index unavailable in {} ({}); reading references from the dump",
              indexDir,
              e.toString());
        }
      }
      return strongRefsIndex;
    }
  }

  // How INDEXED retained sizes are computed for this dump (strategy, budget; tests adjust it)
  private final ApproximateRetainedSizeComputer.RetainedSizeOptions retainedSizeOptions =
      new ApproximateRetainedSizeComputer.RetainedSizeOptions();

  ApproximateRetainedSizeComputer.RetainedSizeOptions retainedSizeOptions() {
    return retainedSizeOptions;
  }

  /** Receives one object of {@link #forEachIndexedObject}. */
  @FunctionalInterface
  interface IndexedObjectVisitor {
    void visit(long address, long retainedSize, String className);
  }

  /**
   * INDEXED mode: every object {@link #getObjects()} yields, in the same order, with what loading
   * it would give for {@code getRetainedSize()} and {@code getHeapClass().getName()} (null when the
   * class is unknown) — without loading it: the cached instance's size when the object is in the
   * LRU cache (it may hold an exact size), retained.idx otherwise. Requires retained sizes to have
   * been computed. Entries are read without objects.idx's range/id check, as the indexes are
   * consistent by construction (an inconsistent index fails here instead of being skipped).
   */
  void forEachIndexedObject(IndexedObjectVisitor visitor) {
    ObjectIndexReader index = objectIndexReader.view();
    StreamSupport.longStream(addressToId32.keySet().spliterator(), false)
        .filter(addr -> !classAddresses.contains(addr))
        .forEach(
            addr -> {
              int id32 = addressToId32.get(addr);
              int classId = index.classIdOf(id32);
              String className;
              if (classId == -1
                  && (index.flagsOf(id32) & IndexFormat.FLAG_IS_PRIMITIVE_ARRAY) != 0) {
                className = primitiveArrayClassName(index.elementTypeOf(id32));
              } else {
                long classAddress = classId32ToAddress.get(classId);
                if (classAddress == -1) {
                  return; // getObjectByIdInternal fails to load it: getObjects() skips it
                }
                HeapClassImpl cls = getClassByIdInternal(classAddress);
                className = cls != null ? cls.getName() : null;
              }
              // An instance still in the LRU cache may carry an exact size from an earlier exact
              // computation; getObjects() would hand out that instance, so it wins.
              HeapObjectImpl cached = getCachedObject(addr);
              long retained = cached != null ? cached.getRetainedSize() : -1;
              if (retained == -1 && retainedSizeReader != null) {
                try {
                  retained = retainedSizeReader.getRetainedSize(id32);
                } catch (IllegalArgumentException e) {
                  retained = -1; // out of range: resolve it the way a loaded object does
                }
              }
              if (retained == -1) {
                HeapObjectImpl obj = getObjectByIdInternal(addr);
                if (obj == null) return;
                retained = obj.getRetainedSize();
              }
              visitor.visit(addr, retained, className);
            });
  }

  private static String primitiveArrayClassName(int elementType) {
    return switch (elementType) {
      case BasicType.BOOLEAN -> "[Z";
      case BasicType.CHAR -> "[C";
      case BasicType.FLOAT -> "[F";
      case BasicType.DOUBLE -> "[D";
      case BasicType.BYTE -> "[B";
      case BasicType.SHORT -> "[S";
      case BasicType.INT -> "[I";
      case BasicType.LONG -> "[J";
      default -> "[?";
    };
  }

  /** INDEXED mode: objects.idx reader; null in IN_MEMORY mode. */
  ObjectIndexReader getObjectIndexReader() {
    return objectIndexReader;
  }

  /** INDEXED mode: 32-bit class id to class address; null in IN_MEMORY mode. */
  it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap getClassId32ToAddress() {
    return classId32ToAddress;
  }

  /** INDEXED mode: 32-bit object id to address; null in IN_MEMORY mode. */
  it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap getId32ToAddress() {
    return id32ToAddress;
  }

  /**
   * Returns the inbound count reader for indexed parsing mode. Package-private for use by
   * ApproximateRetainedSizeComputer.
   *
   * @return inbound count reader, or null if in in-memory mode or not yet built
   */
  InboundCountReader getInboundCountReader() {
    return inboundCountReader;
  }

  /**
   * Returns the address-to-ID mapping for indexed parsing mode. Package-private for use by
   * ApproximateRetainedSizeComputer.
   *
   * @return address-to-ID mapping, or null if in in-memory mode
   */
  Long2IntOpenHashMap getAddressToId32() {
    return addressToId32;
  }

  @Override
  public int getGcRootCount() {
    return gcRoots.size();
  }

  @Override
  public long getTotalHeapSize() {
    return totalHeapSize;
  }

  @Override
  public void computeDominators() {
    computeDominators((ApproximateRetainedSizeComputer.ProgressCallback) null);
  }

  @Override
  public void computeDominators(HeapDumpParser.ProgressCallback progressCallback) {
    computeDominators(
        progressCallback == null
            ? null
            : (ApproximateRetainedSizeComputer.ProgressCallback) progressCallback::onProgress);
  }

  @Override
  public void computeFullDominatorTree(HeapDumpParser.ProgressCallback progressCallback) {
    computeFullDominatorTree(
        progressCallback == null
            ? null
            : (DominatorTreeComputer.ProgressCallback) progressCallback::onProgress);
  }

  /**
   * Ensures retained sizes are computed, triggering computation if needed. This is called
   * automatically when retainedSize is accessed for the first time. Thread-safe and idempotent.
   */
  @Override
  public void ensureRetainedSizesComputed() {
    if (!dominatorsComputed) {
      synchronized (this) {
        if (!dominatorsComputed) {
          System.err.println();
          System.err.println("Computing retained sizes on first access (will be cached)...");

          // Create progress callback that prints to stderr
          ApproximateRetainedSizeComputer.ProgressCallback progressCallback =
              (progress, message) -> {
                System.err.printf(Locale.ROOT, "\r%s: %.1f%%", message, progress * 100);
                System.err.flush();
              };

          computeDominators(progressCallback);

          // Clear progress line
          System.err.print("\r" + " ".repeat(120) + "\r");
          System.err.println("Retained sizes computed and cached.");
          System.err.flush();
        }
      }
    }
  }

  /**
   * Gets retained size from the index for a given object ID. Returns -1 if not available.
   * Package-private for use by HeapObjectImpl.
   */
  long getRetainedSizeFromIndex(long objectId) {
    if ((retainedSizeReader == null && heapRetainedSizes == null) || addressToId32 == null) {
      return -1;
    }

    int id32 = addressToId32.get(objectId);
    if (id32 == -1) {
      return -1;
    }
    long[] heapSizes = heapRetainedSizes;
    if (heapSizes != null && id32 < heapSizes.length) {
      return heapSizes[id32];
    }

    try {
      return retainedSizeReader.getRetainedSize(id32);
    } catch (IllegalArgumentException e) {
      return -1;
    }
  }

  /**
   * Computes approximate retained sizes with optional progress callback.
   *
   * @param progressCallback optional callback for progress updates
   */
  public void computeDominators(ApproximateRetainedSizeComputer.ProgressCallback progressCallback) {
    if (dominatorsComputed) return;
    synchronized (this) {
      if (dominatorsComputed) return;
      LOG.debug("Computing approximate retained sizes for {} objects...", objectCount);

      if (progressCallback != null) {
        progressCallback.onProgress(0.0, "Initializing retained size computation");
      }

      // For indexed mode, ensure inbound index is built first
      ensureInboundIndexBuilt(progressCallback);

      if (options.parsingMode() == HeapDumpParser.ParsingMode.INDEXED) {
        // Streaming mode with persistent storage - avoids loading all 114M objects into memory
        LOG.info("Using streaming computation with persistent retained size storage");

        if (progressCallback != null) {
          progressCallback.onProgress(0.01, "Creating retained size storage");
        }

        try {
          // Create persistent storage writer for ALL id32 values (including classes)
          // Classes will have retained size = 0, but this avoids complex id32 remapping
          int totalEntries = addressToId32.size(); // includes classes
          io.jafar.hdump.index.RetainedSizeWriter writer =
              new io.jafar.hdump.index.RetainedSizeWriter(indexDir, totalEntries);

          try {
            // All id32 values (objects + classes) in order, on the on-disk reference graph
            ApproximateRetainedSizeComputer.computeAllIndexed(this, writer, progressCallback);
          } finally {
            writer.close(); // Atomic commit to retained.idx
          }

          // Open reader for future queries
          retainedSizeReader = new io.jafar.hdump.index.RetainedSizeReader(indexDir);
          LOG.info("Retained sizes persisted to {}", indexDir.resolve("retained.idx"));

        } catch (java.io.IOException e) {
          throw new RuntimeException("Failed to compute retained sizes in streaming mode", e);
        }
      } else {
        // In-memory mode: objects already in unbounded map, set retained sizes directly on objects
        ApproximateRetainedSizeComputer.computeAll(
            this, objectsByIdUnbounded, gcRoots, progressCallback);
      }

      dominatorsComputed = true;
    } // end synchronized
  }

  /**
   * Ensures inbound reference index is built for retained size computation.
   *
   * <p>This is only needed for indexed parsing mode. In in-memory mode, inbound references are
   * tracked directly if enabled via ParserOptions.
   *
   * <p>The inbound index is built on-demand when first needed (progressive indexing strategy). Once
   * built, it's persisted to disk for instant reuse on subsequent opens.
   *
   * <p>Package-private for testing.
   *
   * @throws RuntimeException if index building fails
   */
  void ensureInboundIndexBuilt(ApproximateRetainedSizeComputer.ProgressCallback progressCallback) {
    if (inboundIndexBuilt || options.parsingMode() != HeapDumpParser.ParsingMode.INDEXED) {
      return;
    }

    synchronized (this) {
      if (inboundIndexBuilt) {
        return; // Double-check after acquiring lock
      }

      try {
        Path inboundIndexFile = indexDir.resolve(IndexFormat.INBOUND_INDEX_NAME);

        if (Files.exists(inboundIndexFile)) {
          // Index already exists, just open it
          LOG.info("Loading existing inbound index from {}", inboundIndexFile);
          inboundCountReader = new InboundCountReader(indexDir);
        } else {
          // Build inbound index on-demand
          LOG.info(
              "Building inbound reference index for {} objects (first retained-size query)...",
              objectCount);
          long startTime = System.currentTimeMillis();

          // Pass progressCallback through instead of hardcoding LOG
          // Convert ApproximateRetainedSizeComputer.ProgressCallback to
          // InboundIndexBuilder.ProgressCallback
          InboundIndexBuilder.ProgressCallback indexBuilderCallback =
              progressCallback != null
                  ? (progress, message) -> progressCallback.onProgress(progress, message)
                  : (progress, message) ->
                      LOG.debug(
                          "Index building {}: {}%",
                          message, String.format(Locale.ROOT, "%.1f", progress * 100));

          // From the strong-reference index when it is available (it is built for the retained
          // sizes that follow anyway): the same counts without a second scan of the dump.
          StrongRefsIndex stored = strongRefsIndex();
          int[] counts = stored != null ? InboundCounts.count(this, stored) : null;
          if (counts != null) {
            InboundIndexBuilder.writeInboundIndex(indexDir, counts);
          } else {
            InboundIndexBuilder.buildInboundIndex(
                path, indexDir, addressToId32, classesById, indexBuilderCallback);
          }

          long elapsedMs = System.currentTimeMillis() - startTime;
          LOG.info("Inbound index built in {} seconds", elapsedMs / 1000.0);

          // Open the newly built index
          inboundCountReader = new InboundCountReader(indexDir);
        }

        inboundIndexBuilt = true;
      } catch (IOException e) {
        throw new RuntimeException("Failed to build inbound reference index", e);
      }
    }
  }

  /**
   * Writes the inbound index into {@code dir} by scanning the dump, as before {@link
   * InboundCounts}; for tests that hold the two to the same counts.
   */
  void scanInboundIndexInto(Path dir) throws IOException {
    InboundIndexBuilder.buildInboundIndex(path, dir, addressToId32, classesById, (p, m) -> {});
  }

  /**
   * Package-private method called by HeapObjectImpl when retained size is accessed. Ensures
   * dominator computation (or approximation) has been performed before returning retained size.
   */
  void ensureDominatorsComputed() {
    // For indexed mode, build inbound index first if needed
    ensureInboundIndexBuilt(null);
    computeDominators();
  }

  /**
   * Computes full dominator tree with exact retained sizes and dominator relationships.
   *
   * <p>This is more expensive than approximate computation but provides:
   *
   * <ul>
   *   <li>Exact retained sizes (not approximations)
   *   <li>Full dominator tree structure
   *   <li>Ability to query dominated objects
   * </ul>
   *
   * @param progressCallback optional callback for progress updates
   */
  public void computeFullDominatorTree(DominatorTreeComputer.ProgressCallback progressCallback) {
    if (fullDominatorTreeComputed) return;
    synchronized (this) { // as computeDominators: both write retained.idx in INDEXED mode
      if (fullDominatorTreeComputed) return;
      computeFullDominatorTreeLocked(progressCallback);
    }
  }

  private void computeFullDominatorTreeLocked(
      DominatorTreeComputer.ProgressCallback progressCallback) {
    LOG.info("Computing full dominator tree for {} objects...", objectCount);

    if (objectIndexReader != null) {
      // Unreachable objects keep an approximate size in retained.idx (it persists across opens;
      // with -1 there, a later session could never compute it), so make sure there is one.
      if (retainedSizeReader == null) {
        try {
          computeDominators();
        } catch (RuntimeException e) { // e.g. retained.idx cannot be written: sizes stay in heap
          LOG.warn(
              "Approximate retained sizes unavailable ({}); unreachable objects get -1",
              e.toString());
        }
      }
      // null (no writable index directory): references are decoded from the dump instead
      computeFullDominatorTreeIndexed(strongRefsIndex(), progressCallback);
      dominatorsComputed = true;
      fullDominatorTreeComputed = true;
      return;
    }

    dominatorChildrenMap =
        DominatorTreeComputer.computeFull(this, objectsByIdUnbounded, gcRoots, progressCallback);
    dominatorsComputed = true;
    fullDominatorTreeComputed = true;
  }

  /**
   * INDEXED mode: Lengauer-Tarjan over the strong-reference graph by id32 (nodes id32 + 1, class
   * entries excluded — the object-based path, over getObjects(), never had them as nodes, so GC
   * roots and references naming a class are dropped as before), without loading objects. Edges come
   * from strongrefs.idx, or are decoded from the dump when {@code stored} is null.
   *
   * <p>Exact retained sizes replace retained.idx, so they survive the LRU cache and a reopen;
   * unreachable objects keep their approximate size (computed first if there was none), class
   * entries 0. If retained.idx cannot be replaced, the sizes are kept in heap for this dump instead
   * (8 bytes per id32), with a warning. Kept in heap either way: the immediate dominator of every
   * node and the children CSR (about 12 bytes per id32). Transient: what {@link
   * DominatorTreeComputer#compute} needs (about 70 bytes per id32 plus 4 per reference at its
   * peak), then 12 bytes per id32 for the results. A caller still holding an evicted instance keeps
   * its old size; fresh lookups see the new one.
   */
  private void computeFullDominatorTreeIndexed(
      StrongRefsIndex stored, DominatorTreeComputer.ProgressCallback progressCallback) {
    long startTime = System.currentTimeMillis();
    IndexedRefs refs = new IndexedRefs(this, stored);
    final int count = refs.size();
    final int n = count + 1;
    java.util.BitSet classEntry = new java.util.BitSet(count);
    for (int i = 0; i < count; i++) {
      if (refs.isClassEntry(i)) classEntry.set(i);
    }
    int[] roots =
        DominatorTreeComputer.rootNodes(
            gcRoots,
            addr -> {
              int i = addressToId32.get(addr);
              return i < 0 || classEntry.get(i) ? -1 : i + 1;
            },
            n);
    DominatorTreeComputer.Tree tree =
        DominatorTreeComputer.compute(
            n,
            roots,
            (w, out) -> {
              int k = refs.strongRefs(w - 1);
              int[] r = refs.refs();
              for (int j = 0; j < k; j++) {
                if (!classEntry.get(r[j])) out.add(r[j] + 1);
              }
            },
            v -> refs.shallowSize(v - 1),
            progressCallback);

    int[] idomByNode = new int[n];
    java.util.Arrays.fill(idomByNode, -1);
    long[] sizes = new long[count];
    for (int i = 0; i < count; i++) {
      sizes[i] = classEntry.get(i) ? 0 : storedRetainedSize(i);
    }
    for (int w = 1; w < tree.reached; w++) {
      int v = tree.vertex[w];
      int d = tree.idom[w];
      idomByNode[v] = d != 0 ? tree.vertex[d] : 0;
      sizes[v - 1] = tree.retained[w];
    }

    boolean persisted = false;
    try {
      io.jafar.hdump.index.RetainedSizeWriter writer =
          new io.jafar.hdump.index.RetainedSizeWriter(indexDir, count);
      try {
        for (int i = 0; i < count; i++) writer.writeEntry(i, sizes[i]);
      } finally {
        writer.close();
      }
      io.jafar.hdump.index.RetainedSizeReader old = retainedSizeReader;
      retainedSizeReader = new io.jafar.hdump.index.RetainedSizeReader(indexDir);
      if (old != null) old.close();
      persisted = true;
    } catch (IOException | RuntimeException e) {
      LOG.warn(
          "Could not replace {} with exact retained sizes ({}); keeping them in memory for this"
              + " session",
          indexDir.resolve(IndexFormat.RETAINED_INDEX_NAME),
          e.toString());
    }
    heapRetainedSizes = persisted ? null : sizes;
    for (HeapObjectImpl cached : objectsByIdLru.values()) {
      int i = addressToId32.get(cached.getId());
      if (i >= 0) cached.setRetainedSize(sizes[i]);
      cached.setDominator(null); // the dump's idom array answers from now on
    }
    dominatorChildrenMap =
        new DominatorTreeComputer.IndexedChildren(
            addressToId32, id32ToAddress, tree.childStart, tree.children);
    indexedIdom = idomByNode;
    LOG.info(
        "Dominator tree computation completed in {}ms ({} reachable objects, indexed)",
        System.currentTimeMillis() - startTime,
        tree.reached - 1);
  }

  /** The size retained.idx holds for {@code id32}, or -1 (none, or a stale shorter file). */
  private long storedRetainedSize(int id32) {
    if (retainedSizeReader == null) return -1;
    try {
      return retainedSizeReader.getRetainedSize(id32);
    } catch (IllegalArgumentException e) {
      return -1;
    }
  }

  /**
   * INDEXED mode after the full dominator tree: the immediate dominator of {@code id} (null for a
   * GC root, an object reachable from several roots, an unreachable object, or in IN_MEMORY mode).
   */
  HeapObjectImpl indexedDominatorOf(long id) {
    int[] idom = indexedIdom;
    if (idom == null || closed) return null;
    int i = addressToId32.get(id);
    if (i < 0) return null;
    int d = idom[i + 1];
    return d > 0 ? getObjectByIdInternal(id32ToAddress.get(d - 1)) : null;
  }

  /** Returns whether full dominator tree has been computed. */
  @Override
  public boolean hasFullDominatorTree() {
    return fullDominatorTreeComputed;
  }

  /**
   * Computes exact dominators for a subset of "interesting" objects using hybrid approach.
   *
   * <p>This is much more memory-efficient than full dominator tree computation:
   *
   * <ul>
   *   <li>Phase 1: Approximate retained sizes for all objects (~8 bytes/object)
   *   <li>Phase 2: Identify interesting objects (top N retainers)
   *   <li>Phase 3: Exact dominators only for interesting subgraph
   * </ul>
   *
   * <p><strong>Memory savings:</strong> For 100M objects, uses ~1 GB instead of ~15 GB (93%
   * reduction).
   *
   * @param topN number of top retainers to compute exactly
   * @param classPatterns optional class name patterns to include (e.g., "*.ThreadLocal*")
   * @param progressCallback optional progress callback
   */
  public void computeHybridDominators(
      int topN,
      Set<String> classPatterns,
      DominatorTreeComputer.ProgressCallback progressCallback) {

    // INDEXED mode: the passes below read the indexes (retained.idx, objects.idx,
    // strongrefs.idx) instead of loading every object through the bounded LRU cache.

    // IN_MEMORY: build the cached reference graph once; the approximate sizes and the path
    // expansion below both use it (no-op in INDEXED mode)
    pathGraph();

    // Phase 1: Ensure approximate retained sizes computed for all objects
    if (!dominatorsComputed) {
      LOG.info("Computing approximate retained sizes for all {} objects...", objectCount);
      computeDominators();
    }

    // Phase 2: Identify interesting objects (streams through objects with LRU cache in indexed
    // mode)
    LOG.info("Identifying top {} interesting objects for exact computation...", topN);
    LongOpenHashSet interesting =
        HybridDominatorComputer.identifyInterestingObjects(this, topN, classPatterns);

    // Phase 3: Expand to include dominator paths
    LOG.info("Expanding interesting set to include dominator paths...");
    LongOpenHashSet expanded =
        HybridDominatorComputer.expandToDominatorPaths(this, gcRoots, interesting);

    // Phase 4: Compute exact dominators for subgraph
    LOG.info(
        "Computing exact dominators for {} objects ({}% of heap)...",
        expanded.size(), String.format(Locale.ROOT, "%.2f", expanded.size() * 100.0 / objectCount));
    HybridDominatorComputer.computeExactForSubgraph(this, gcRoots, expanded, progressCallback);

    LOG.info(
        "Hybrid dominator computation complete: {} objects with exact retained sizes",
        expanded.size());
  }

  /**
   * Computes exact dominators for specific objects matching a filter.
   *
   * <p>This allows targeted exact computation for specific classes or patterns.
   *
   * @param classPatterns class name patterns to match (e.g., "java.util.HashMap", "*.cache.*")
   * @param progressCallback optional progress callback
   */
  public void computeExactForClasses(
      Set<String> classPatterns, DominatorTreeComputer.ProgressCallback progressCallback) {

    // Note: In indexed mode, streams through objects with LRU cache for memory efficiency

    // Ensure approximate computed first
    if (!dominatorsComputed) {
      computeDominators();
    }

    // Pre-compile patterns once to avoid recompiling per object
    List<Pattern> compiledPatterns =
        classPatterns.stream().map(HeapDumpImpl::compilePattern).collect(Collectors.toList());

    // Identify all objects matching patterns (streams without materializing all objects)
    LongOpenHashSet matching = new LongOpenHashSet();
    getObjects()
        .forEach(
            obj -> {
              if (obj.getHeapClass() != null) {
                String className = obj.getHeapClass().getName();
                for (Pattern p : compiledPatterns) {
                  if (p.matcher(className).matches()) {
                    matching.add(obj.getId());
                    break;
                  }
                }
              }
            });

    if (matching.isEmpty()) {
      LOG.warn("No objects matched patterns: {}", classPatterns);
      return;
    }

    LOG.info("Found {} objects matching patterns", matching.size());

    // Expand and compute exact
    LongOpenHashSet expanded =
        HybridDominatorComputer.expandToDominatorPaths(this, gcRoots, matching);
    HybridDominatorComputer.computeExactForSubgraph(this, gcRoots, expanded, progressCallback);
  }

  private static Pattern compilePattern(String pattern) {
    if (pattern.equals("*")) {
      return Pattern.compile(".*");
    }
    String regex =
        pattern.replace(".", "\\.").replace("*", ".*").replace("?", ".").replace("$", "\\$");
    return Pattern.compile(regex);
  }

  @Override
  public boolean hasDominators() {
    return dominatorsComputed;
  }

  /**
   * Gets all objects dominated by the given object.
   *
   * <p>Requires full dominator tree to be computed first.
   *
   * @param dominator the dominating object
   * @return list of dominated objects (empty if full tree not computed)
   */
  @Override
  public List<HeapObject> getDominatedObjects(HeapObject dominator) {
    if (!fullDominatorTreeComputed || dominatorChildrenMap == null) {
      return Collections.emptyList();
    }

    // O(1) lookup using cached children map instead of O(N) scan
    long[] childrenIds = dominatorChildrenMap.childIds(dominator.getId());
    if (childrenIds.length == 0) {
      return Collections.emptyList();
    }

    List<HeapObject> dominated = new ArrayList<>(childrenIds.length);
    for (long childId : childrenIds) {
      // Use getObjectByIdInternal so indexed-mode objects are loaded from disk if not in LRU cache.
      // getCachedObject() only returns objects already in memory, leaving the list empty for any
      // child that was evicted, which causes dominatedCount=0 even when retainedSize > 0.
      HeapObjectImpl obj = getObjectByIdInternal(childId);
      if (obj != null) {
        dominated.add(obj);
      }
    }
    return dominated;
  }

  // Strong-reference graph reused by path queries (IN_MEMORY mode only; built on first query,
  // dropped by close()). Own lock: building must not wait for a dominator computation.
  private volatile HeapGraph pathGraph;
  private final Object pathGraphLock = new Object();

  // BFS tree over pathGraph from this dump's GC roots and statics (4 bytes per object), built on
  // the first path query and dropped by close(); answers every later query for these roots.
  private volatile PathFinder.PathTree pathTree;

  // INDEXED mode: the same BFS tree over id32 nodes (4 bytes per object), built on the first path
  // query and dropped by close(). Without it every query ran a BFS of its own over the whole
  // reference graph. Guarded by pathGraphLock; indexedPathTreeFailed: a build met an object it
  // could not load, so queries search on their own (and fail as they did, if they reach it).
  private volatile PathFinder.PathTree indexedPathTree;
  private volatile boolean indexedPathTreeFailed;

  /**
   * INDEXED mode: the BFS tree for {@code roots}, or null when queries must search on their own.
   * Cached only for this dump's own GC roots, as {@link #pathTree}.
   */
  PathFinder.PathTree indexedPathTree(List<GcRootImpl> roots) {
    PathFinder.PathTree t = indexedPathTree;
    if (t != null && t.builtFrom(roots)) {
      return t;
    }
    if (indexedPathTreeFailed || !sameRootIds(roots, gcRoots)) {
      return null;
    }
    synchronized (pathGraphLock) {
      t = indexedPathTree;
      if (t == null && !indexedPathTreeFailed && !closed) {
        t = PathFinder.buildIndexedPathTree(this, roots);
        if (t == null) {
          indexedPathTreeFailed = true;
        } else if (!closed) {
          indexedPathTree = t;
        }
      }
    }
    return t;
  }

  /** The cached INDEXED path tree if one has been built, without building it. */
  PathFinder.PathTree cachedIndexedPathTree() {
    return indexedPathTree;
  }

  /** The cached path tree if one has been built, without building it. */
  PathFinder.PathTree cachedPathTree() {
    return pathTree;
  }

  /**
   * The BFS tree over {@code g} for {@code roots}. Cached only for this dump's own GC roots (same
   * ids, same order); any other root list gets a tree of its own, not kept.
   */
  PathFinder.PathTree pathTree(HeapGraph g, List<GcRootImpl> roots) {
    PathFinder.PathTree t = pathTree;
    if (t != null && t.builtFrom(roots)) {
      return t;
    }
    if (!sameRootIds(roots, gcRoots)) {
      return PathFinder.buildPathTree(this, g, roots);
    }
    synchronized (pathGraphLock) {
      t = pathTree;
      if (t == null) {
        t = PathFinder.buildPathTree(this, g, roots);
        if (pathGraph == g) { // not if close() ran meanwhile
          pathTree = t;
        }
      }
    }
    return t;
  }

  private static boolean sameRootIds(List<GcRootImpl> a, List<GcRootImpl> b) {
    if (a.size() != b.size()) return false;
    for (int i = 0; i < a.size(); i++) {
      if (a.get(i).getObjectId() != b.get(i).getObjectId()) return false;
    }
    return true;
  }

  /** The cached path graph if one has been built, without building it. */
  HeapGraph cachedPathGraph() {
    return pathGraph;
  }

  /**
   * The strong-reference graph of all objects, built on first use and kept for later queries;
   * {@code null} in INDEXED mode, where objects are not all in memory.
   */
  HeapGraph pathGraph() {
    if (objectIndexReader != null) {
      return null;
    }
    HeapGraph g = pathGraph;
    if (g == null) {
      synchronized (pathGraphLock) {
        g = pathGraph;
        if (g == null) {
          g = HeapGraph.build(objectsByIdUnbounded, true);
          pathGraph = g;
        }
      }
    }
    return g;
  }

  @Override
  public List<PathStep> findPathToGcRoot(HeapObject obj) {
    return PathFinder.findShortestPath(this, obj, gcRoots);
  }

  /**
   * Caches an object in the appropriate storage (unbounded map or LRU cache). In-memory mode: uses
   * unbounded fastutil map. Indexed mode: uses bounded LRU cache.
   */
  private void cacheObject(long objectId, HeapObjectImpl obj) {
    if (objectsByIdLru != null) {
      objectsByIdLru.put(objectId, obj);
    } else {
      objectsByIdUnbounded.put(objectId, obj);
    }
  }

  /** Retrieves a cached object from appropriate storage. Returns null if not cached. */
  private HeapObjectImpl getCachedObject(long objectId) {
    if (objectsByIdLru != null) {
      return objectsByIdLru.get(objectId);
    } else {
      return objectsByIdUnbounded.get(objectId);
    }
  }

  /**
   * Returns all currently cached objects for iteration. Used by algorithms that need to process all
   * cached objects.
   */
  private java.util.Collection<HeapObjectImpl> getCachedObjects() {
    if (objectsByIdLru != null) {
      return objectsByIdLru.values();
    } else {
      return objectsByIdUnbounded.values();
    }
  }

  /**
   * Returns the number of objects currently cached in memory. In indexed mode with LRU cache, this
   * may be less than total object count.
   */
  private int getCachedObjectCount() {
    if (objectsByIdLru != null) {
      return objectsByIdLru.size();
    } else {
      return objectsByIdUnbounded.size();
    }
  }

  @Override
  public void close() throws IOException {
    // Capture cache size before clearing
    int cachedObjects = getCachedObjectCount();

    // Other threads' entries cannot be removed from here; emptying their slots releases their
    // views of the mapped buffer (see threadLocalReader).
    closed = true;
    synchronized (readerSlots) {
      for (ReaderSlot slot : readerSlots) {
        slot.view = null;
      }
      readerSlots.clear();
    }
    threadLocalReader.remove();

    reader.close();
    if (objectIndexReader != null) {
      objectIndexReader.close();
    }
    if (inboundCountReader != null) {
      inboundCountReader.close();
    }
    if (retainedSizeReader != null) {
      retainedSizeReader.close();
    }
    indexedIdom = null;
    dominatorChildrenMap = null;
    heapRetainedSizes = null;
    synchronized (strongRefsLock) {
      closed = true;
      if (strongRefsIndex != null) {
        strongRefsIndex.close();
        strongRefsIndex = null;
      }
    }
    if (classInstancesOffsetReader != null) {
      classInstancesOffsetReader.close();
    }
    if (classInstancesDataReader != null) {
      classInstancesDataReader.close();
    }

    synchronized (pathGraphLock) {
      pathGraph = null;
      pathTree = null;
      indexedPathTree = null;
    }

    // Clear object caches to free memory
    if (objectsByIdLru != null) {
      objectsByIdLru.clear();
    }
    if (objectsByIdUnbounded != null) {
      objectsByIdUnbounded.clear();
    }

    LOG.debug("Closed heap dump and released {} cached objects", cachedObjects);
  }
}
