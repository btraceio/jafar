package io.jafar.hdump.impl;

/**
 * The inbound reference counts of an INDEXED dump ({@code inbound.idx}), counted from its {@link
 * StrongRefsIndex} instead of a second scan of the HPROF file.
 *
 * <p>{@code inbound.idx} counts, per object, the references to it from every object field of every
 * instance and every element of every object array, duplicates included, for references that name
 * an object ({@link io.jafar.hdump.index.InboundIndexBuilder}). The strong-reference index holds
 * exactly those references already translated to 32-bit ids, except the fields it leaves out:
 * {@code referent} and {@code discovered} of {@code Reference} instances. Counting is therefore one
 * sequential pass over the stored references, plus a read of those fields for the instances of
 * {@code Reference} subclasses — instead of a scan of the whole dump with an address lookup for
 * every reference.
 */
final class InboundCounts {

  private InboundCounts() {}

  /**
   * Returns the inbound count of every id32, or null when the indexes do not describe the same
   * objects (then the caller scans the dump).
   */
  static int[] count(HeapDumpImpl dump, StrongRefsIndex stored) {
    int n = dump.getObjectIndexReader().getEntryCount();
    if (n != dump.getAddressToId32().size()) {
      return null;
    }
    StrongRefsIndex s = stored.view();
    int[] counts = new int[n];
    long total = s.start(n);
    for (long e = 0; e < total; e++) {
      counts[s.ref(e)]++;
    }
    IndexedRefs refs = new IndexedRefs(dump);
    for (int v = 0; v < n; v++) {
      int k = refs.nonStrongRefs(v);
      if (k > 0) {
        int[] r = refs.refs();
        for (int i = 0; i < k; i++) {
          counts[r[i]]++;
        }
      }
    }
    return counts;
  }
}
