package io.jafar.shell.index;

import io.jafar.parser.api.RecordingIndex;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Where recording indexes ({@link RecordingIndex}) live between sessions, and when one may answer
 * for a recording.
 *
 * <p><b>Location.</b> One file per recording path, {@code <digest>.jfri}, in the user's cache
 * directory: {@value #DIR_PROPERTY} when set, else {@code $XDG_CACHE_HOME/jafar/jfr-index}, else
 * {@code ~/.cache/jafar/jfr-index}. Never beside the recording by default: recordings sit in
 * read-only, shared or untrusted directories ({@code doc/plans/jfr-sidecar-index.md}, sections 6
 * and 11). A sidecar {@code <recording>.jfri} is read and written only when asked for by name
 * ({@link #readSidecar}, {@link #writeSidecar}).
 *
 * <p><b>Validity.</b> An index answers only when, at the time of the lookup, it reads back intact
 * (magic, version, CRC, structure: {@link RecordingIndex#read}), was built by the running Jafar,
 * and the recording's size, modification time and chunk headers (re-walked: about a millisecond per
 * 700 chunks warm) are those it was built for. Anything else is a miss, and the caller scans.
 *
 * <p><b>Trust.</b> An index is a set of claims anyone who can write the file can make up, so the
 * directory and the file must belong to the user running the shell and be writable by nobody else;
 * otherwise the index is ignored. The reader is a parser of untrusted input and fails closed.
 *
 * <p><b>Writes</b> go to a temporary file in the same directory, renamed into place atomically, so
 * a concurrent reader sees the old file or the new one, never part of one. Two concurrent writers
 * produce equal files; the last rename wins.
 *
 * <p>Nothing here throws: an unusable cache means no index and a scan. Every miss is reported with
 * its reason in {@link Lookup} and at debug level, so the fallback is visible (rule R3).
 */
public final class RecordingIndexStore {
  private static final Logger LOG = LoggerFactory.getLogger(RecordingIndexStore.class);

  /**
   * {@code false} turns indexes off: none is read, built or written. The reference the differential
   * tests compare against (with the index off, a query must give what it gives with it), and an
   * escape hatch.
   */
  public static final String ENABLED_PROPERTY = "jafar.index";

  /** The directory indexes are kept in, overriding the user cache directory. */
  public static final String DIR_PROPERTY = "jafar.index.dir";

  /** The extension of an index file, in the cache and for a sidecar. */
  public static final String EXTENSION = ".jfri";

  /** The largest index file read; at about 3.4 KB per chunk, a recording of 300,000 chunks. */
  static final long MAX_INDEX_BYTES = 1L << 30;

  /** Why a lookup gave an index or did not. */
  public enum Status {
    /** The index describes the recording as it is now. */
    VALID,
    /** Indexes are turned off ({@value #ENABLED_PROPERTY}{@code =false}). */
    DISABLED,
    /** No cache directory could be determined. */
    NO_DIRECTORY,
    /** No index has been stored for this path. */
    ABSENT,
    /** The directory or the file belongs to another user, or others can write it. */
    UNTRUSTED,
    /** The file does not read as an index. */
    CORRUPT,
    /** An intact index, of another build or of the file as it was before. */
    STALE,
    /** The recording or the index could not be read. */
    ERROR
  }

  /**
   * The outcome of a lookup.
   *
   * @param status why the index answers, or why not
   * @param index the index when {@code status} is {@link Status#VALID}, else {@code null}
   * @param file the index file looked at, or {@code null}
   * @param detail a short explanation for a person
   */
  public record Lookup(Status status, RecordingIndex index, Path file, String detail) {
    /** The index, when it may answer. */
    public Optional<RecordingIndex> valid() {
      return Optional.ofNullable(status == Status.VALID ? index : null);
    }
  }

  private final Path directory;
  private final boolean enabled;

  /**
   * A store in {@code directory}.
   *
   * @param directory where index files live, or {@code null} when there is none
   * @param enabled whether indexes are read and written at all
   */
  public RecordingIndexStore(Path directory, boolean enabled) {
    this.directory = directory;
    this.enabled = enabled;
  }

  /**
   * The store this process uses, configured from {@value #ENABLED_PROPERTY}, {@value
   * #DIR_PROPERTY}, {@code XDG_CACHE_HOME} and {@code user.home} as they are at the time of the
   * call.
   *
   * @return the default store
   */
  public static RecordingIndexStore defaultStore() {
    boolean enabled = !"false".equalsIgnoreCase(System.getProperty(ENABLED_PROPERTY));
    return new RecordingIndexStore(defaultDirectory(), enabled);
  }

  private static Path defaultDirectory() {
    String explicit = System.getProperty(DIR_PROPERTY);
    if (explicit != null && !explicit.isBlank()) {
      return Paths.get(explicit.trim());
    }
    String xdg = System.getenv("XDG_CACHE_HOME");
    if (xdg != null && !xdg.isBlank()) {
      return Paths.get(xdg.trim(), "jafar", "jfr-index");
    }
    String home = System.getProperty("user.home");
    if (home == null || home.isBlank()) {
      return null;
    }
    return Paths.get(home, ".cache", "jafar", "jfr-index");
  }

  /**
   * Whether indexes are read and written.
   *
   * @return {@code false} when {@value #ENABLED_PROPERTY} is {@code false}
   */
  public boolean enabled() {
    return enabled && directory != null;
  }

  /**
   * The directory indexes live in.
   *
   * @return the directory, or {@code null}
   */
  public Path directory() {
    return directory;
  }

  /**
   * The cache file of {@code recording}'s index: keyed by the recording's absolute path, so a file
   * replaced in place overwrites its old index, and a copy elsewhere gets its own.
   *
   * @param recording a recording path
   * @return the index file, or {@code null} without a directory
   */
  public Path indexFile(Path recording) {
    if (directory == null) {
      return null;
    }
    String key = recording.toAbsolutePath().normalize().toString();
    return directory.resolve(digest(key) + EXTENSION);
  }

  /**
   * The stored index of {@code recording}, when it may answer for the file as it is now.
   *
   * @param recording a recording path
   * @return the index, or empty
   */
  public Optional<RecordingIndex> find(Path recording) {
    return lookup(recording).valid();
  }

  /**
   * Looks up the stored index of {@code recording} and says why it may answer or why not.
   *
   * @param recording a recording path
   * @return the outcome, never {@code null}
   */
  public Lookup lookup(Path recording) {
    Lookup result = doLookup(recording);
    if (LOG.isDebugEnabled()) {
      LOG.debug(
          "Recording index for {}: {} ({}){}",
          recording,
          result.status(),
          result.detail(),
          result.file() != null ? " at " + result.file() : "");
    }
    return result;
  }

  private Lookup doLookup(Path recording) {
    if (!enabled) {
      return new Lookup(Status.DISABLED, null, null, "-D" + ENABLED_PROPERTY + "=false");
    }
    if (directory == null) {
      return new Lookup(Status.NO_DIRECTORY, null, null, "no user cache directory");
    }
    Path file = indexFile(recording);
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      return new Lookup(Status.ABSENT, null, file, "no index stored for this path");
    }
    String distrust = distrustDirectory(directory);
    if (distrust == null) {
      distrust = distrust(file);
    }
    if (distrust != null) {
      return new Lookup(Status.UNTRUSTED, null, file, distrust);
    }
    return check(file, recording);
  }

  /**
   * Reads the index in {@code file} and checks it against {@code recording} as it is now.
   *
   * @param file an index file
   * @param recording the recording it should describe
   */
  private static Lookup check(Path file, Path recording) {
    RecordingIndex index;
    try {
      long size = Files.size(file);
      if (size > MAX_INDEX_BYTES) {
        return new Lookup(Status.CORRUPT, null, file, "index file of " + size + " bytes");
      }
      try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
        index = RecordingIndex.read(in);
      }
    } catch (IOException | RuntimeException e) {
      return new Lookup(Status.CORRUPT, null, file, String.valueOf(e.getMessage()));
    }
    String mismatch;
    try {
      mismatch = index.mismatch(RecordingIndex.fingerprint(recording));
    } catch (IOException | RuntimeException e) {
      return new Lookup(Status.ERROR, null, file, "recording: " + e.getMessage());
    }
    if (mismatch != null) {
      return new Lookup(Status.STALE, null, file, mismatch);
    }
    return new Lookup(Status.VALID, index, file, "built by " + index.builder());
  }

  /**
   * Stores {@code index} as {@code recording}'s, if it describes the file as it is now: an index of
   * an unfinished recording, of another build or of another state of the file is not written.
   *
   * @param recording the recording
   * @param index its index
   * @return whether the index was stored; a failure is reported at debug level
   */
  public boolean save(Path recording, RecordingIndex index) {
    if (!enabled()) {
      return false;
    }
    try {
      String mismatch = index.mismatch(RecordingIndex.fingerprint(recording));
      if (mismatch != null || !index.isComplete()) {
        LOG.debug("Recording index for {} not stored: {}", recording, mismatch);
        return false;
      }
      ensureDirectory(directory);
      String distrust = distrustDirectory(directory);
      if (distrust != null) {
        LOG.debug("Recording index for {} not stored: {}", recording, distrust);
        return false;
      }
      writeAtomically(directory, indexFile(recording), index);
      return true;
    } catch (IOException | RuntimeException e) {
      LOG.debug("Recording index for {} not stored: {}", recording, e.toString());
      return false;
    }
  }

  /**
   * The sidecar path of {@code recording}: {@code <recording>.jfri} beside it.
   *
   * @param recording a recording path
   * @return the sidecar path
   */
  public static Path sidecarFile(Path recording) {
    return recording.resolveSibling(recording.getFileName() + EXTENSION);
  }

  /**
   * Reads the sidecar {@code sidecar} as an index of {@code recording}. Only for a sidecar the user
   * named: nothing reads one by default, because whoever can write beside a recording can make its
   * index lie. The caller should say that the answer came from it.
   *
   * @param sidecar the index file the user named
   * @param recording the recording it should describe
   * @return the outcome; never {@link Status#UNTRUSTED}, since the user chose the file
   */
  public static Lookup readSidecar(Path sidecar, Path recording) {
    if (!Files.isRegularFile(sidecar)) {
      return new Lookup(Status.ABSENT, null, sidecar, "no such file");
    }
    return check(sidecar, recording);
  }

  /**
   * Writes {@code index} beside {@code recording}, as {@link #sidecarFile}, when asked for: for a
   * recording to be shared with its index. Same checks and atomic write as {@link #save}.
   *
   * @param recording the recording
   * @param index its index
   * @return the sidecar written
   * @throws IOException if the index does not describe the recording, or writing fails
   */
  public static Path writeSidecar(Path recording, RecordingIndex index) throws IOException {
    String mismatch = index.mismatch(RecordingIndex.fingerprint(recording));
    if (mismatch != null || !index.isComplete()) {
      throw new IOException("the index does not describe " + recording + ": " + mismatch);
    }
    Path sidecar = sidecarFile(recording).toAbsolutePath();
    writeAtomically(sidecar.getParent(), sidecar, index);
    return sidecar;
  }

  private static void writeAtomically(Path dir, Path target, RecordingIndex index)
      throws IOException {
    Path temp = Files.createTempFile(dir, ".jfri-", ".tmp"); // owner-only on POSIX
    try {
      try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(temp))) {
        index.write(out);
      }
      try {
        Files.move(
            temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException e) {
        // Not written in place instead: a reader could then see half a file
        throw new IOException("the file system cannot rename atomically in " + dir, e);
      }
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  private static void ensureDirectory(Path dir) throws IOException {
    if (Files.isDirectory(dir)) {
      return;
    }
    if (Files.getFileStore(existingAncestor(dir)).supportsFileAttributeView("posix")) {
      Files.createDirectories(
          dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    } else {
      Files.createDirectories(dir);
    }
  }

  private static Path existingAncestor(Path dir) {
    Path p = dir.toAbsolutePath();
    while (p != null && !Files.exists(p)) {
      p = p.getParent();
    }
    return p == null ? dir.toAbsolutePath().getRoot() : p;
  }

  /**
   * {@link #distrust} for the directory a symbolic link to it leads to: a linked cache directory is
   * common, and what matters is who can write where the files are.
   */
  static String distrustDirectory(Path dir) {
    try {
      return distrust(dir.toRealPath());
    } catch (IOException | SecurityException e) {
      return "cannot resolve " + dir + ": " + e;
    }
  }

  /**
   * Why {@code path} may not be trusted with indexes, or {@code null}: it must be owned by the user
   * running this process and, where the file system has POSIX permissions, writable by nobody else.
   * A symbolic link is not followed.
   */
  static String distrust(Path path) {
    try {
      PosixFileAttributeView posix =
          Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
      UserPrincipal owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS);
      String me = System.getProperty("user.name");
      if (me != null && !me.equals(owner.getName())) {
        return path + " belongs to " + owner.getName() + ", not " + me;
      }
      if (posix != null) {
        Set<PosixFilePermission> perms = posix.readAttributes().permissions();
        if (perms.contains(PosixFilePermission.GROUP_WRITE)
            || perms.contains(PosixFilePermission.OTHERS_WRITE)) {
          return path + " is writable by others (" + PosixFilePermissions.toString(perms) + ")";
        }
      }
      if (Files.isSymbolicLink(path)) {
        return path + " is a symbolic link";
      }
      return null;
    } catch (IOException | UnsupportedOperationException | SecurityException e) {
      return "cannot check who may write " + path + ": " + e;
    }
  }

  private static String digest(String key) {
    try {
      byte[] hash =
          MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(hash, 0, 16);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }
}
