package jfr

import (
	"fmt"
	"math"
	"time"
)

// chunkHeaderSize is the fixed size, in bytes, of a JFR chunk header:
// magic(4) + major(2) + minor(2) + 7 * int64 + features(4).
const chunkHeaderSize = 68

// magicBE is "FLR\0" read as a big-endian 32 bit integer.
const magicBE int32 = 0x464C5200

// VIREL native chunks (https://github.com/btraceio/virel,
// doc/TraceContainerFormat.md §3.9) keep the JFR header layout of offsets 4..67
// under the magic "VIRL" and add a 64-bit writer id. Same constants as the Java
// parser's ChunkHeader.
const (
	// magicVIRL is "VIRL" read as a big-endian 32 bit integer.
	magicVIRL int32 = 0x5649524C
	// nativeHeaderSize is the size of a VIREL native chunk header: the 68 JFR
	// bytes and the writer id (spec §3.9.2).
	nativeHeaderSize = 76
	// nativeMajor is the native major this parser implements: 0, the VIREL draft.
	nativeMajor = 0
	// nativeSignature is bit 7 of the flags' high byte at offset 66 (§3.9.2).
	nativeSignature = 0x80
	// flagStreaming is bit 2 of the flags' low byte at offset 67 (§3.9.6).
	flagStreaming = 0x04
	// endOfPartition is the registered event type id that ends a streaming
	// chunk (§4.4).
	endOfPartition = 8
)

// ChunkHeader describes a single chunk of a JFR recording.
//
// Offsets are relative to the start of the chunk, matching the on-disk
// encoding.
type ChunkHeader struct {
	// Order is the 1-based index of the chunk within the recording.
	Order int
	// Offset is the byte offset of the chunk within the recording.
	Offset int64
	// Major and Minor are the JFR format version.
	Major int16
	Minor int16
	// Size is the total size of the chunk in bytes, header included.
	Size int64
	// ConstantPoolOffset is the chunk-relative offset of the first checkpoint event.
	ConstantPoolOffset int64
	// MetadataOffset is the chunk-relative offset of the metadata event.
	MetadataOffset int64
	// StartNanos is the chunk start time in nanoseconds since the epoch.
	StartNanos int64
	// Duration is the chunk duration in nanoseconds, whatever the tick
	// frequency: only event fields are in ticks.
	Duration int64
	// StartTicks is the chunk start time expressed in ticks.
	StartTicks int64
	// Frequency is the number of ticks per second.
	Frequency int64
	// Features carries the chunk feature flags. Bit 0 selects the compressed
	// (varint) integer encoding, which every JVM-written recording uses. In a
	// VIREL native chunk the low 16 bits are the native flags instead.
	Features int32
	// Native reports a VIREL native chunk ("VIRL") rather than a JFR chunk.
	Native bool
	// WriterID is the writer id of a VIREL native chunk (0 = unspecified); 0
	// for a JFR chunk.
	WriterID int64
	// Streaming reports a VIREL native chunk whose header is in the streaming
	// state: it declares size 0, and Size is the extent found by walking its
	// events through END_OF_PARTITION (spec §3.9.6).
	Streaming bool
	// StreamingComplete reports whether a streaming chunk ended with its
	// END_OF_PARTITION event. Always true for finalized and JFR chunks.
	StreamingComplete bool
}

// HeaderSize returns the size of the chunk header: 76 bytes for a VIREL native
// chunk, 68 for a JFR chunk.
func (h *ChunkHeader) HeaderSize() int {
	if h.Native {
		return nativeHeaderSize
	}
	return chunkHeaderSize
}

// tickOrigin is the tick value that corresponds to StartNanos. JFR ticks are
// absolute on the producer's counter, so it is StartTicks; VIREL native ticks
// are chunk-relative, so it is 0 (spec §4.2).
func (h *ChunkHeader) tickOrigin() int64 {
	if h.Native {
		return 0
	}
	return h.StartTicks
}

// featureCompressedInts is the chunk feature flag selecting varint encoded
// integers; see jdk.jfr.internal.consumer.ChunkHeader.
const featureCompressedInts int32 = 1

// FileState is the first byte of the features word (offset 64). The JVM keeps
// it non-zero while it writes the chunk (255 while it rewrites the header) and
// sets it to 0 when the chunk is finished; the JDK's own reader decides
// "finished" by it (jdk.jfr.internal.consumer.ChunkHeader.refresh, JDK 21).
func (h *ChunkHeader) FileState() int { return int(uint32(h.Features) >> 24) }

// MarkedUnfinished reports whether the header carries a producer's mark of a
// chunk still being written: no duration yet (async-profiler's placeholder
// header writes 0 until it finishes the chunk) or a non-zero FileState (the
// JVM's). The mark alone decides nothing; see isUnfinishedTail.
//
// A finalized VIREL native chunk may leave its duration 0 (unknown, spec
// §3.9.6), so for one only a non-zero FileState and a streaming chunk without
// its END_OF_PARTITION terminator mark it as still being written.
func (h *ChunkHeader) MarkedUnfinished() bool {
	if h.Native {
		return h.FileState() != 0 || !h.StreamingComplete
	}
	return h.Duration == 0 || h.FileState() != 0
}

// isUnfinishedTail reports whether this is an unfinished last chunk that a
// reader skips instead of rejecting: it is MarkedUnfinished, and either
// declares more bytes than the left ones (counted from the chunk's first byte;
// async-profiler declares 1 GiB until it finishes the chunk) or has a payload
// but no metadata or constant pool offset yet and ends exactly at the end of
// the data. An
// unfinished chunk with another chunk after it is not a tail. Same rule as the
// Java parser's ChunkHeader.isUnfinishedTail.
func (h *ChunkHeader) isUnfinishedTail(left int64) bool {
	if !h.MarkedUnfinished() {
		return false
	}
	if h.Native {
		return h.Size > left || (!h.StreamingComplete && h.Size == left)
	}
	return h.Size > left || (h.Size > chunkHeaderSize && (h.MetadataOffset == 0 || h.ConstantPoolOffset == 0) && h.Size == left)
}

// CompressedInts reports whether the chunk encodes integers as varints.
// The varint regime is mandatory in a VIREL native chunk (spec §3.9.2).
func (h *ChunkHeader) CompressedInts() bool {
	return h.Native || h.Features&featureCompressedInts != 0
}

func (h *ChunkHeader) String() string {
	native := ""
	if h.Native {
		native = fmt.Sprintf(", native, writerId=0x%x", uint64(h.WriterID))
		if h.Streaming {
			native += ", streaming"
			if !h.StreamingComplete {
				native += " (incomplete)"
			}
		}
	}
	return fmt.Sprintf("ChunkHeader{order=%d, offset=%d, version=%d.%d, size=%d, cpOffset=%d, metaOffset=%d, startNanos=%d, duration=%d, startTicks=%d, frequency=%d, compressedInts=%t%s}",
		h.Order, h.Offset, h.Major, h.Minor, h.Size, h.ConstantPoolOffset, h.MetadataOffset,
		h.StartNanos, h.Duration, h.StartTicks, h.Frequency, h.CompressedInts(), native)
}

// readChunkHeader decodes a chunk header at the start of the reader, whose data
// runs from the chunk's first byte to the end of the recording (a streaming
// VIREL chunk's extent is found by walking its events).
func readChunkHeader(r *reader, index int, offset int64) (*ChunkHeader, error) {
	h := &ChunkHeader{Order: index, Offset: offset, StreamingComplete: true}
	magic := r.readInt32()
	if r.err != nil {
		return nil, r.err
	}
	if magic != magicBE && magic != magicVIRL {
		return nil, fmt.Errorf("invalid JFR magic number: 0x%08x at offset %d", uint32(magic), offset)
	}
	h.Native = magic == magicVIRL
	h.Major = r.readInt16()
	h.Minor = r.readInt16()
	h.Size = r.readInt64()
	h.ConstantPoolOffset = r.readInt64()
	h.MetadataOffset = r.readInt64()
	h.StartNanos = r.readInt64()
	h.Duration = r.readInt64()
	h.StartTicks = r.readInt64()
	h.Frequency = r.readInt64()
	h.Features = r.readInt32()
	if h.Native {
		flagsHigh := (h.Features >> 8) & 0xFF
		flagsLow := h.Features & 0xFF
		// A VIRL chunk without the signature, or of a native major this parser
		// does not implement, is foreign (spec §3.9.5): it must not be read by
		// these rules.
		if flagsHigh&nativeSignature == 0 || h.Major != nativeMajor {
			unsigned := ""
			if flagsHigh&nativeSignature == 0 {
				unsigned = " without the native signature"
			}
			return nil, fmt.Errorf("chunk %d at offset %d is a VIREL chunk of native major %d%s; only native major %d is supported",
				index, offset, h.Major, unsigned, nativeMajor)
		}
		h.WriterID = r.readInt64()
		if r.err != nil {
			return nil, r.err
		}
		h.Streaming = flagsLow&flagStreaming != 0 && h.Size == 0
		if h.Streaming {
			// A streaming chunk's header is never patched: its extent and its
			// last state snapshot are found by walking its size-prefixed events
			// through END_OF_PARTITION (spec §3.9.6). A non-zero size is
			// authoritative even while the flag is still set.
			extent, terminated, lastSnapshot := walkStreamingChunk(r.data)
			h.Size = extent
			h.StreamingComplete = terminated
			if h.ConstantPoolOffset == 0 {
				h.ConstantPoolOffset = lastSnapshot
			}
		}
	}
	if r.err != nil {
		return nil, r.err
	}
	if headerSize := int64(h.HeaderSize()); h.Size < headerSize {
		return nil, fmt.Errorf("chunk %d: size %d is smaller than the chunk header (%d bytes)", index, h.Size, headerSize)
	}
	if h.Frequency <= 0 {
		return nil, fmt.Errorf("chunk %d: invalid tick frequency %d", index, h.Frequency)
	}
	return h, nil
}

// walkStreamingChunk walks a streaming chunk's events from the end of its header
// through its END_OF_PARTITION event. data runs from the chunk's first byte to
// the end of the recording. It returns the chunk's extent, whether
// END_OF_PARTITION was found and the chunk-relative offset of the last state
// snapshot (0 if none). An unterminated chunk runs to the end of the data
// (spec §3.9.6): a torn last event is part of it, not the start of another
// chunk. Same walk as the Java parser's ChunkHeader.walkStreamingChunk.
func walkStreamingChunk(data []byte) (extent int64, terminated bool, lastSnapshot int64) {
	r := newReader(data)
	end := int64(len(data))
	pos := int64(nativeHeaderSize)
	for pos < end {
		r.seek(int(pos))
		size := r.readVarint()
		if r.err != nil || size <= 0 || size > end-pos {
			break // a torn or incomplete event at the end of the data
		}
		typeID := r.readVarint()
		if r.err != nil {
			break
		}
		if typeID == 1 {
			lastSnapshot = pos
		}
		pos += size
		if typeID == endOfPartition {
			return pos, true, lastSnapshot
		}
	}
	return end, false, lastSnapshot
}

// ChunkInfo exposes the timing information of a chunk and converts the
// tick-based values found in event fields to wall-clock values.
type ChunkInfo struct {
	// Header is the raw chunk header.
	Header *ChunkHeader

	startNanos   int64
	startTicks   int64
	nanosPerTick float64
}

func newChunkInfo(h *ChunkHeader) *ChunkInfo {
	return &ChunkInfo{
		Header:       h,
		startNanos:   h.StartNanos,
		startTicks:   h.tickOrigin(),
		nanosPerTick: 1e9 / float64(h.Frequency),
	}
}

// ID returns the 1-based index of the chunk within the recording.
func (c *ChunkInfo) ID() int { return c.Header.Order }

// StartTime returns the chunk start time.
func (c *ChunkInfo) StartTime() time.Time {
	return time.Unix(0, c.startNanos)
}

// Duration returns the chunk duration. The header stores it in nanoseconds,
// so it is not converted with the tick frequency.
func (c *ChunkInfo) Duration() time.Duration {
	return time.Duration(c.Header.Duration)
}

// Size returns the chunk size in bytes.
func (c *ChunkInfo) Size() int64 { return c.Header.Size }

// AsDurationNanos converts a tick count to a duration in nanoseconds.
func (c *ChunkInfo) AsDurationNanos(ticks int64) int64 {
	return roundHalfUp(float64(ticks) * c.nanosPerTick)
}

// AsDuration converts a tick count to a duration.
func (c *ChunkInfo) AsDuration(ticks int64) time.Duration {
	return time.Duration(c.AsDurationNanos(ticks))
}

// AsEpochNanos converts a tick timestamp to nanoseconds since the epoch.
func (c *ChunkInfo) AsEpochNanos(ticks int64) int64 {
	return c.startNanos + roundHalfUp(float64(ticks-c.startTicks)*c.nanosPerTick)
}

// AsTime converts a tick timestamp to a wall-clock time.
func (c *ChunkInfo) AsTime(ticks int64) time.Time {
	return time.Unix(0, c.AsEpochNanos(ticks))
}

// roundHalfUp mirrors java.lang.Math.round: round half towards positive
// infinity. Go's math.Round rounds half away from zero, which differs for
// negative half-way values.
func roundHalfUp(v float64) int64 {
	return int64(math.Floor(v + 0.5))
}
