package jfr

import (
	"fmt"
	"unicode/utf16"
)

// JFR string encodings, as written by the JVM's chunk writer.
const (
	strNull     = 0
	strEmpty    = 1
	strConstant = 2
	strUTF8     = 3
	strCharArr  = 4
	strLatin1   = 5
	// strBytes is VIREL BYTES: a length and raw bytes, in native chunks only
	// (VIREL spec §4.1).
	strBytes = 6
)

// readString decodes a JFR encoded string.
//
// It returns the decoded value and whether the encoded string was null. cp may
// be nil while decoding the metadata string table, in which case a constant
// reference resolves against that very table.
func readString(r *reader, md *Metadata, cp *chunkParser) (string, bool, error) {
	id := r.readByte()
	if r.err != nil {
		return "", false, r.err
	}
	switch id {
	case strNull:
		return "", true, nil
	case strEmpty:
		return "", false, nil
	case strConstant:
		ptr := r.readVarint()
		if r.err != nil {
			return "", false, r.err
		}
		if ptr == 0 && md.native && md.stringTypeID >= 0 {
			// VIREL native chunks: pool key 0 is null (VIREL spec §2, §5.4).
			return "", true, nil
		}
		if md.stringTypeID < 0 {
			// Within the metadata event a constant reference points into the
			// metadata string table itself.
			s, err := md.str(ptr)
			return s, false, err
		}
		if cp == nil {
			return "", true, nil
		}
		// String field values may be interned in the java.lang.String
		// constant pool; this is how the JMC writer emits them.
		pool := cp.pools.get(md.stringTypeID)
		if pool == nil {
			return "", false, cp.pools.missing(fmt.Errorf("string constant %d referenced, but the chunk has no java.lang.String pool", ptr))
		}
		v, err := pool.value(ptr)
		if err != nil {
			return "", false, err
		}
		if s, ok := v.(string); ok {
			return s, false, nil
		}
		// A dangling reference used to read as a null string; it means a
		// corrupted recording, or a pool that could not be indexed.
		if v == nil {
			return "", false, cp.pools.missing(fmt.Errorf("string constant %d not found in the java.lang.String pool", ptr))
		}
		return "", false, fmt.Errorf("string constant %d is not a string: %T", ptr, v)
	case strUTF8, strLatin1:
		size := r.readVarint()
		if r.err != nil {
			return "", false, r.err
		}
		if size == 0 {
			return "", false, nil
		}
		if size < 0 || size > int64(r.remaining()) {
			return "", false, fmt.Errorf("string of %d byte(s) exceeds the remaining %d byte(s)", size, r.remaining())
		}
		buf := r.data[r.pos : r.pos+int(size)]
		r.pos += int(size)
		if id == strLatin1 {
			return latin1ToString(buf), false, nil
		}
		if cp != nil {
			return cp.strings.lookup(buf), false, nil
		}
		return string(buf), false, nil
	case strBytes:
		if !md.native {
			return "", false, fmt.Errorf("unexpected string constant id: %d", id)
		}
		// A string is what a string field yields, so each byte becomes the
		// code point of the same value (ISO-8859-1), as in the Java parser.
		size := r.readVarint()
		if r.err != nil {
			return "", false, r.err
		}
		if size < 0 || size > int64(r.remaining()) {
			return "", false, fmt.Errorf("byte string of %d byte(s) exceeds the remaining %d byte(s)", size, r.remaining())
		}
		buf := r.data[r.pos : r.pos+int(size)]
		r.pos += int(size)
		return latin1ToString(buf), false, nil
	case strCharArr:
		size := r.readVarint()
		if r.err != nil {
			return "", false, r.err
		}
		if size == 0 {
			return "", false, nil
		}
		if size < 0 || size > int64(r.remaining()) {
			return "", false, fmt.Errorf("char array of %d entries exceeds the remaining %d byte(s)", size, r.remaining())
		}
		chars := make([]uint16, size)
		for i := range chars {
			chars[i] = uint16(r.readVarint())
		}
		if r.err != nil {
			return "", false, r.err
		}
		return string(utf16.Decode(chars)), false, nil
	default:
		return "", false, fmt.Errorf("unexpected string constant id: %d", id)
	}
}

// skipString advances over a JFR encoded string without decoding it. native
// admits the VIREL BYTES encoding.
func skipString(r *reader, native bool) error {
	id := r.readByte()
	if r.err != nil {
		return r.err
	}
	if id == strBytes && !native {
		return fmt.Errorf("unexpected string constant id: %d", id)
	}
	switch id {
	case strUTF8, strLatin1, strBytes:
		size := r.readVarint()
		if r.err != nil {
			return r.err
		}
		if size < 0 || size > int64(r.remaining()) {
			return fmt.Errorf("string of %d byte(s) exceeds the remaining %d byte(s)", size, r.remaining())
		}
		r.skip(int(size))
	case strCharArr:
		size := r.readVarint()
		if r.err != nil {
			return r.err
		}
		if size < 0 || size > int64(r.remaining()) {
			return fmt.Errorf("char array of %d entries exceeds the remaining %d byte(s)", size, r.remaining())
		}
		for i := int64(0); i < size; i++ {
			r.readVarint()
		}
	case strConstant:
		r.readVarint()
	case strNull, strEmpty:
		// no payload
	default:
		// Not "no payload": an unknown encoding has a payload of unknown length,
		// and skipping only the id byte would misalign everything after it -
		// every later constant pool entry when indexing a pool.
		if r.err != nil {
			return r.err
		}
		return fmt.Errorf("unexpected string constant id: %d", id)
	}
	return r.err
}

// stringCache deduplicates decoded strings within a chunk.
//
// The same string is written out over and over in a recording - a GC phase
// name, a flag name, a thread state - and decoding one allocates. Keeping the
// strings recently decoded from a given byte sequence turns the repeats into a
// comparison. This mirrors CachedStringParser in the Java parser, widened from
// its single entry to a small direct-mapped table so that interleaved event
// types do not evict each other on every event.
//
// Strings are immutable in Go, so handing the same one out repeatedly is safe;
// it also means a recording full of repeated strings holds one copy instead of
// one per event.
type stringCache struct {
	entries [stringCacheSize]string
}

// stringCacheSize is a power of two so the hash can be masked. It is small
// enough to stay in cache and large enough for the handful of distinct strings
// a chunk repeats.
const stringCacheSize = 128

// lookup returns the cached string equal to buf, decoding and remembering it on
// a miss. Comparing a string against a []byte does not allocate, so a hit costs
// only the hash and the comparison.
func (c *stringCache) lookup(buf []byte) string {
	h := uint32(2166136261)
	for _, b := range buf {
		h = (h ^ uint32(b)) * 16777619
	}
	slot := h & (stringCacheSize - 1)
	if cached := c.entries[slot]; len(cached) == len(buf) && cached == string(buf) {
		return cached
	}
	s := string(buf)
	c.entries[slot] = s
	return s
}

// latin1ToString decodes ISO-8859-1 bytes, where every byte maps to the code
// point of the same value.
func latin1ToString(b []byte) string {
	runes := make([]rune, len(b))
	for i, c := range b {
		runes[i] = rune(c)
	}
	return string(runes)
}
