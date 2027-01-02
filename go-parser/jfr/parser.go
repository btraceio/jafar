// Package jfr implements an untyped parser for JDK Flight Recorder (JFR)
// recordings.
//
// It is a Go port of the untyped API of the Jafar parser: events are handed to
// the caller as map[string]any keyed by field name, with the following value
// types:
//
//	JFR type            Go type
//	------------------------------------------------------
//	boolean             bool
//	byte                int8
//	char                uint16
//	short               int16
//	int                 int64 (sign extended from 32 bits)
//	long                int64
//	float               float32
//	double              float64
//	java.lang.String    string, or nil for a null string
//	inline complex      map[string]any
//	constant pool ref   *Ref (resolve with Ref.Value)
//	array               *Array; Array.Elems is []int64 for int and long,
//	                    []float32, []float64, []int16 or []uint16 for float,
//	                    double, short or char, and []any otherwise
//
// Fields annotated with jdk.jfr.Timestamp(TICKS) and jdk.jfr.Timespan(TICKS)
// are normalised: timestamps become nanoseconds since the epoch and timespans
// become nanosecond durations, so callers never deal with raw ticks.
//
// Constant pool references are resolved lazily and cached per chunk, which
// keeps the cost of a large stack trace pool proportional to the number of
// distinct entries rather than to the number of events referencing them.
package jfr

import (
	"errors"
	"fmt"
	"math"
	"os"
)

// ErrStop can be returned from an event handler to stop parsing without
// reporting an error.
var ErrStop = errors.New("jfr: parsing stopped")

// Event is a single decoded JFR event.
type Event struct {
	// Type is the event type as declared in the chunk metadata.
	Type *ClassType
	// Values holds the event fields keyed by field name.
	Values map[string]any
	// Chunk describes the chunk the event was read from.
	Chunk *ChunkInfo
}

// Get looks a value up by path; see the package level Get function.
func (e *Event) Get(path ...any) any {
	return Get(e.Values, path...)
}

// NoStartTime is the EventHeader.StartTime of an event whose type has no
// startTime field of type long (not an array, not a constant pool reference).
const NoStartTime = math.MinInt64

// EventHeader is what Options.OnEventHeader receives for an event, without the
// event being decoded.
type EventHeader struct {
	// Type is the event type.
	Type *ClassType
	// Size is the event's size in bytes as the recording stores it, header
	// included.
	Size int64
	// StartTime is the value the decoded event carries under "startTime":
	// nanoseconds since the epoch for a jdk.jfr.Timestamp(TICKS) field, which
	// every JDK event has, otherwise the stored value; or NoStartTime when the
	// type has no long startTime field. The fields before it are skipped, not
	// decoded.
	StartTime int64
	// Chunk describes the chunk the event belongs to.
	Chunk *ChunkInfo
}

// EventFunc is called for every decoded event. Returning ErrStop ends parsing
// successfully; any other error aborts parsing and is returned from Parse.
//
// The Values map is not reused between events, but constant pool values
// reachable through *Ref are shared within a chunk and must not be mutated.
type EventFunc func(*Event) error

// Options tunes a parsing run. The zero value decodes every event and reports
// the first decoding error.
type Options struct {
	// TypeFilter, when set, is consulted for every event type; events whose
	// type is rejected are skipped without being decoded.
	TypeFilter func(*ClassType) bool

	// StartTime, when set, tells the parser that the caller only wants events
	// whose startTime is in the range, so that it can skip whole chunks that
	// cannot hold one. A skipped chunk costs its header and its metadata; its
	// constant pools and events are not read.
	//
	// It is a hint, not a filter: from the chunks that are read every event the
	// TypeFilter accepts is delivered, in the range or not, so the handler still
	// has to check startTime (TimeRange.Contains). No event that starts in the
	// range is ever withheld.
	//
	// Only the range's lower bound saves work. A chunk that ends before the
	// range begins is skipped; a chunk that starts after the range ends is not,
	// because an event is written when it is committed and can carry a start
	// time long before the chunk it was written to. A chunk that was never
	// finished (its header carries no duration) is always read, and so is one
	// in which a wanted type's startTime is not a tick timestamp.
	StartTime *TimeRange

	// OnChunkStart, when set, is called once per chunk after its metadata and
	// constant pools have been read and before any of its events are decoded.
	// Returning ErrStop ends parsing successfully; any other error aborts it.
	// A header-only chunk has empty metadata.
	// It is not called for a chunk skipped because of StartTime.
	OnChunkStart func(*ChunkInfo, *Metadata) error

	// OnChunkSkipped, when set, is called once per chunk skipped because of
	// StartTime, after its metadata has been read; neither OnChunkStart nor
	// OnChunkEnd is called for such a chunk. Returning ErrStop ends parsing
	// successfully; any other error aborts it.
	OnChunkSkipped func(*ChunkInfo, *Metadata) error

	// OnChunkEnd, when set, is called once per chunk after its last event.
	OnChunkEnd func(*ChunkInfo) error

	// OnEventHeader, when set, is called for every event whose type
	// HeaderFilter accepts (every event when HeaderFilter is nil), before the
	// event is decoded and whether or not it is: an event TypeFilter rejects is
	// still skipped without being decoded, so with a TypeFilter that rejects
	// everything the parser reads each event's header and nothing more, which
	// is what counting events per type needs (CountEvents does that). It is not
	// called for an event whose type the chunk metadata does not declare.
	// Returning ErrStop ends parsing successfully; any other error aborts it.
	//
	// While it is set, Options.StartTime skips no chunk: OnEventHeader asks for
	// every chunk.
	OnEventHeader func(EventHeader) error

	// HeaderFilter, when set, selects the event types OnEventHeader is called
	// for.
	HeaderFilter func(*ClassType) bool

	// headerWithoutStartTime makes every EventHeader carry NoStartTime without
	// reading the payload. CountEvents sets it: a count needs no start time.
	headerWithoutStartTime bool

	// ReuseValues lets the parser recycle the maps, arrays and constant pool
	// references that make up an event, per event type, so that after the first
	// event of a type decoding it allocates almost nothing.
	//
	// It changes the handler contract: with ReuseValues set, an Event and
	// everything reachable from its Values - nested maps, arrays and *Ref
	// values - are only valid until the handler returns, and are overwritten by
	// the next event of the same type. A handler that keeps an event, stores it
	// in a slice, or hands it to another goroutine must either leave this off or
	// take a copy first (ResolveDeepMap returns one for the event's own fields).
	//
	// Values resolved from a constant pool are cached in their pool and are not
	// recycled, so they stay valid either way.
	ReuseValues bool

	// OnError is called for recoverable decoding problems: a checkpoint chain
	// that cannot be followed, a constant pool referring to an undeclared type,
	// or a single event that fails to decode. Parsing continues when it returns
	// nil and aborts with the returned error otherwise.
	//
	// When OnError is nil recoverable problems are ignored and parsing
	// continues, which is what reading a non-conforming recording on a
	// best-effort basis needs. Pass FailOnError to turn them into hard
	// failures instead.
	//
	// Problems that leave the parser without a resynchronisation point - a bad
	// chunk magic, an out-of-range chunk size, undecodable chunk metadata,
	// broken event framing (an event whose size runs past its chunk, or a
	// chunk that ends inside an event's size or type) - always abort parsing
	// and are never reported here.
	OnError func(error) error
}

// FailOnError is an Options.OnError implementation that turns every recoverable
// decoding problem into a parsing failure.
func FailOnError(err error) error { return err }

// Parser reads a JFR recording held in memory.
//
// A Parser is read-only and may be reused for any number of parsing runs, but a
// single run is not safe for concurrent use.
type Parser struct {
	data []byte
	name string
	// unfinished is the unfinished last chunk the latest walk stopped at.
	unfinished *ChunkHeader
	// container is the VIREL container data was read from, once opened; data
	// then holds its chunk streams. See container.go.
	container *Container
	// streamEnds are the end offsets in data of the container streams it was
	// joined from, ascending; nil for a chunk sequence.
	streamEnds []int
	// streamRecovered says, for each entry of streamEnds, whether it is a run
	// recovered from an incomplete container stream: there the walk skips
	// what is not a readable chunk instead of failing (§3.7, §3.9.4).
	streamRecovered []bool
	// Diagnostics receives the problems a walk reads past rather than fails
	// on: a foreign chunk bridged over, a chunk cut short. Nil discards them.
	Diagnostics func(msg string)
}

// UnfinishedChunk returns the header of the recording's last chunk if the
// latest Parse, ParseWith, ChunkHeaders or CountEvents stopped at it because it
// is still being written, or nil. Such a walk reads every chunk before it and
// nothing of it: a recording that is still being written gives its finished
// chunks. An unfinished chunk with another chunk after it is an error.
func (p *Parser) UnfinishedChunk() *ChunkHeader { return p.unfinished }

// Open reads the JFR recording at path into memory and returns a parser for it.
func Open(path string) (*Parser, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	p := NewParser(data)
	p.name = path
	return p, nil
}

// NewParser returns a parser reading the given recording bytes. The slice is
// retained, not copied, and must not be modified while the parser is in use.
func NewParser(data []byte) *Parser {
	return &Parser{data: data, name: "<memory>"}
}

// Parse decodes every event of the recording and calls fn for each of them.
func (p *Parser) Parse(fn EventFunc) error {
	return p.ParseWith(Options{}, fn)
}

// ParseWith decodes the recording using the given options.
//
// Chunks are processed in recording order and fn is called from the calling
// goroutine, so events arrive in the order they appear in the file.
func (p *Parser) ParseWith(opts Options, fn EventFunc) error {
	if fn == nil {
		fn = func(*Event) error { return nil }
	}
	err := p.parse(opts, fn)
	if errors.Is(err, ErrStop) {
		return nil
	}
	return err
}

// ChunkHeaders scans the recording and returns the header of every chunk
// without decoding metadata, constant pools or events.
func (p *Parser) ChunkHeaders() ([]*ChunkHeader, error) {
	var headers []*ChunkHeader
	err := p.forEachChunk(func(h *ChunkHeader, _ []byte) error {
		headers = append(headers, h)
		return nil
	})
	if err != nil {
		return nil, err
	}
	return headers, nil
}

// forEachChunk walks the chunk sequence, handing each chunk's header and its
// bytes (the header included, so that chunk-relative offsets apply) to fn.
func (p *Parser) forEachChunk(fn func(*ChunkHeader, []byte) error) error {
	if err := p.openContainer(); err != nil {
		return err
	}
	offset := 0
	index := 1
	streamIndex := 0
	p.unfinished = nil
	for offset < len(p.data) {
		for streamIndex < len(p.streamEnds)-1 && p.streamEnds[streamIndex] <= offset {
			streamIndex++
		}
		limit := len(p.data)
		if p.streamEnds != nil {
			limit = p.streamEnds[streamIndex]
		}
		if next := foreignChunkEnd(p.data[offset:limit]); next >= 0 {
			p.diagnose("bytes %d..%d before chunk %d are a foreign chunk (another JFR or VIREL native major, or a VIRL header without the native signature) and are not read",
				offset, offset+next, index)
			offset += next
			continue
		}
		recovered := p.streamRecovered != nil && p.streamRecovered[streamIndex]
		header, err := p.chunkHeaderAt(offset, limit, index)
		if err == nil && recovered && (header.Size > int64(limit-offset) || header.isUnfinishedTail(int64(limit-offset))) {
			// In a run recovered from an incomplete container stream, a chunk
			// that runs past the run ends at a gap: a JFR chunk cannot be read
			// without its end (§3.9.4).
			err = errors.New("the chunk runs past the run, into a gap")
		}
		if err != nil {
			if !recovered {
				return err
			}
			next := limit
			if q := nextImplementedChunk(p.data[offset+1 : limit]); q >= 0 {
				next = offset + 1 + q
			}
			p.diagnose("bytes %d..%d of a run recovered from an incomplete VIREL container stream are not read: no readable chunk at %d (%v)",
				offset, next, offset, err)
			offset = next
			continue
		}
		if header.isUnfinishedTail(int64(limit - offset)) {
			// The producer is still writing this chunk; every chunk before it is complete.
			p.unfinished = header
			if p.streamEnds == nil || streamIndex == len(p.streamEnds)-1 {
				return nil
			}
			// It ends its container stream, not the ones after it.
			p.diagnose("chunk %d at offset %d is unfinished (declared size %d, %d byte(s) left) and is not read; reading on in the next stream",
				index, offset, header.Size, limit-offset)
			offset = limit
			continue
		}
		if !header.CompressedInts() && !header.headerOnly() {
			return fmt.Errorf("%s: chunk %d does not use the compressed integer encoding (features 0x%x); only varint encoded chunks are supported",
				p.name, index, uint32(header.Features))
		}
		if header.Size <= 0 || header.Size > int64(limit-offset) {
			return fmt.Errorf("%s: chunk %d declares size %d but only %d byte(s) are left",
				p.name, index, header.Size, limit-offset)
		}
		end := offset + int(header.Size)
		if header.Truncated {
			// The data ends inside this native chunk: its whole events are read
			// (spec §3.9.4), and the torn rest of its stream is not another
			// chunk.
			lost := header.MetadataOffset == 0
			msg := ""
			if lost {
				msg = "; its metadata is lost, so none is"
			}
			p.diagnose("chunk %d at offset %d is cut short (%d byte(s) left); reading its events up to its last whole event at %d%s",
				index, offset, limit-offset, end, msg)
			if lost {
				offset = limit
				continue
			}
		}
		if err := fn(header, p.data[offset:end]); err != nil {
			return err
		}
		offset = end
		if header.Truncated {
			offset = limit
		}
		index++
	}
	return nil
}

// chunkHeaderAt reads the header of the chunk at offset, whose stream ends at
// limit.
func (p *Parser) chunkHeaderAt(offset, limit, index int) (*ChunkHeader, error) {
	if err := checkMagic(p.data[offset:limit], p.name, offset); err != nil {
		return nil, err
	}
	needed := chunkHeaderSize
	if isNativeMagic(p.data[offset:limit]) {
		needed = nativeHeaderSize
	}
	if remaining := limit - offset; remaining < needed {
		return nil, fmt.Errorf("%s: truncated chunk %d: %d byte(s) left, %d needed for a chunk header",
			p.name, index, remaining, needed)
	}
	header, err := readChunkHeader(newReader(p.data[offset:limit]), index, int64(offset))
	if err != nil {
		return nil, fmt.Errorf("%s: %w", p.name, err)
	}
	return header, nil
}

// diagnose reports a problem the walk reads past to Diagnostics, if set.
func (p *Parser) diagnose(format string, args ...any) {
	if p.Diagnostics != nil {
		p.Diagnostics(fmt.Sprintf("%s: ", p.name) + fmt.Sprintf(format, args...))
	}
}

func (p *Parser) parse(opts Options, fn EventFunc) error {
	return p.forEachChunk(func(header *ChunkHeader, data []byte) error {
		c := &chunkParser{
			header:   header,
			info:     newChunkInfo(header),
			data:     data,
			cpReader: newReader(data),
			opts:     &opts,
			diagnose: p.diagnose,
		}
		c.pools = newConstantPools(c)
		if err := c.readChunkMetadata(); err != nil {
			return fmt.Errorf("%s: chunk %d: %w", p.name, header.Order, err)
		}
		if opts.StartTime != nil && opts.OnEventHeader == nil && !needsChunk(opts.TypeFilter, opts.StartTime, header, c.md) {
			if opts.OnChunkSkipped != nil {
				return opts.OnChunkSkipped(c.info, c.md)
			}
			return nil
		}
		if err := c.readCheckpoints(); err != nil {
			return fmt.Errorf("%s: chunk %d: %w", p.name, header.Order, err)
		}
		if opts.OnChunkStart != nil {
			if err := opts.OnChunkStart(c.info, c.md); err != nil {
				return err
			}
		}
		if err := c.readEvents(fn); err != nil {
			var he *handlerError
			if errors.As(err, &he) {
				// The caller's own error is passed through untouched.
				return he.err
			}
			return fmt.Errorf("%s: chunk %d: %w", p.name, header.Order, err)
		}
		if opts.OnChunkEnd != nil {
			if err := opts.OnChunkEnd(c.info); err != nil {
				return err
			}
		}
		return nil
	})
}

// chunkParser holds the decoding state of a single chunk.
type chunkParser struct {
	header *ChunkHeader
	info   *ChunkInfo
	// data is the chunk including its header, so that the chunk-relative
	// offsets carried by the header can be used directly.
	data  []byte
	md    *Metadata
	pools *constantPools
	// cpReader is a dedicated reader used to decode constant pool entries
	// while the event reader stays parked mid-event.
	cpReader *reader
	opts     *Options
	// headerSize is the number of bytes consumed by the chunk header.
	headerSize int
	// refSlab hands out *Ref values in blocks. Constant pool references are the
	// most numerous object the parser creates, and allocating them one at a
	// time dominates its allocation count.
	refSlab []Ref
	// arraySlab hands out Array structs in blocks for arrays inside constant
	// pool entries, which share their pool's lifetime. inPool is set while one
	// is being decoded.
	arraySlab []Array
	inPool    bool
	// Arenas recycle the objects of one event, per event type (each type
	// holds its own; only when Options.ReuseValues is set). arena is the one
	// in use while an event is being decoded, and nil at every other time, so that values cached in a
	// constant pool are never recycled.
	arena *valueArena
	// event is handed to the handler when values are recycled; the Event
	// struct is as short-lived as the values it points at.
	event Event
	// strings deduplicates the strings decoded from this chunk.
	strings stringCache
	// diagnose reports a problem the parse reads past; see Parser.Diagnostics.
	diagnose func(format string, args ...any)
}

func (c *chunkParser) readChunkMetadata() error {
	if c.header.headerOnly() {
		c.md = &Metadata{native: c.header.Native}
		return nil
	}
	if c.header.MetadataOffset <= 0 || c.header.MetadataOffset >= int64(len(c.data)) {
		return fmt.Errorf("metadata offset %d is outside the chunk", c.header.MetadataOffset)
	}
	r := newReader(c.data)
	r.seek(int(c.header.MetadataOffset))
	if r.err != nil {
		return r.err
	}
	ev, err := readMetadata(r, c.header.Native)
	if err != nil {
		return fmt.Errorf("metadata: %w", err)
	}
	c.md = ev.Metadata
	return nil
}

// checkpointFailure reports a problem that may leave some constant pool entries
// of the chunk unindexed. It is remembered so that a reference to a missing
// entry fails its event with it as the cause, rather than resolving to nil.
func (c *chunkParser) checkpointFailure(err error) error {
	c.pools.recordIndexingFailure(err)
	return c.recoverable(err)
}

// readCheckpoints walks the checkpoint chain of the chunk. The chunk header
// points at one end of the chain and every checkpoint carries a signed offset
// delta to the next one, so the chain may run forwards or backwards.
//
// Constant pools are auxiliary data: a chain that cannot be followed to its end
// is reported through Options.OnError and leaves the pools read so far in
// place, rather than failing the chunk.
func (c *chunkParser) readCheckpoints() error {
	if c.header.headerOnly() || (c.header.Native && c.header.ConstantPoolOffset == 0) {
		// A VIREL native chunk need not hold a state snapshot (spec §3.9.2).
		return nil
	}
	if c.header.ConstantPoolOffset <= 0 || c.header.ConstantPoolOffset >= int64(len(c.data)) {
		return c.checkpointFailure(fmt.Errorf("constant pool offset %d is outside the chunk", c.header.ConstantPoolOffset))
	}
	r := newReader(c.data)
	pos := int(c.header.ConstantPoolOffset)
	visited := make(map[int]bool)
	for {
		if visited[pos] {
			return c.checkpointFailure(fmt.Errorf("checkpoint at %d: cyclic checkpoint chain", pos))
		}
		visited[pos] = true
		r.err = nil
		r.seek(pos)
		if r.err != nil {
			return c.checkpointFailure(r.err)
		}
		// readCheckpoint has already passed any problem through checkpointFailure;
		// reporting it again would call OnError twice for one problem.
		next, err := c.readCheckpoint(r)
		if err != nil {
			return err
		}
		if next == 0 {
			return nil
		}
		newPos := pos + next
		if newPos < 0 || newPos >= len(c.data) {
			return c.checkpointFailure(fmt.Errorf("checkpoint at %d: next checkpoint offset %d is outside the chunk", pos, newPos))
		}
		pos = newPos
	}
}

// readCheckpoint reads one checkpoint event and returns the offset delta to the
// next one, or 0 when this is the last checkpoint of the chunk or the chain
// cannot be followed past it.
//
// Every problem found here is reported through recoverable exactly once, and a
// non-nil error is the one OnError returned: the caller must not report it again.
func (c *chunkParser) readCheckpoint(r *reader) (int, error) {
	// Every problem here leaves this checkpoint's pools, and those of the
	// checkpoints after it, unindexed, so it is recorded as an indexing failure.
	fail := func(err error) (int, error) { return 0, c.checkpointFailure(err) }
	start := r.position()
	size := r.readVarint()
	if r.err != nil {
		return fail(r.err)
	}
	if size <= 0 {
		return fail(fmt.Errorf("checkpoint at %d: unexpected event size %d", start, size))
	}
	end := start + int(size)
	if end > len(c.data) {
		return fail(fmt.Errorf("checkpoint at %d: event size %d runs past the chunk", start, size))
	}
	if typeID := r.readVarint(); typeID != 1 {
		return fail(fmt.Errorf("checkpoint at %d: unexpected event type %d (should be 1)", start, typeID))
	}
	r.readVarint() // start time
	r.readVarint() // duration
	nextOffsetDelta := r.readVarint()
	flags := uint8(r.readByte()) // the flush flag; a flag byte in a VIREL native chunk
	if c.header.Native && r.err == nil {
		// Bit 0 FLUSH, bit 7 TYPE_SUMMARY_PRESENT, every other bit zero
		// (VIREL spec §4.4).
		if flags&^(snapshotFlush|snapshotTypeSummary) != 0 {
			return fail(fmt.Errorf("state snapshot at %d: reserved flag bits set (0x%x)", start, flags))
		}
		if flags&snapshotTypeSummary != 0 {
			if err := skipTypeSummary(r, start, end); err != nil {
				return fail(err)
			}
		}
	}
	poolCount := r.readVarint()
	if r.err != nil {
		return fail(r.err)
	}
	if poolCount < 0 || poolCount > int64(end-r.position()) {
		return fail(fmt.Errorf("checkpoint at %d: implausible constant pool count %d", start, poolCount))
	}
	var indexed []indexedEntry
	for i := int64(0); i < poolCount; i++ {
		if err := c.readConstantPool(r, end, &indexed); err != nil {
			// The remaining pools of this checkpoint cannot be located once one
			// of them cannot be read, but the chain itself is still intact.
			if err := c.checkpointFailure(fmt.Errorf("checkpoint at %d: %w", start, err)); err != nil {
				return 0, err
			}
			return int(nextOffsetDelta), nil
		}
	}
	if r.err != nil {
		return fail(r.err)
	}
	// Entries are not length-prefixed, so a wrong length inside one (a corrupted
	// string length varint, say) still skips without error and puts every later
	// entry at the wrong offset; the checkpoint's size is the only check that
	// catches it. Which entry went wrong cannot be known, so none of the entries
	// this checkpoint indexed is kept: references to them fail with this as the
	// cause instead of decoding other bytes. The Java parser and the JDK's own
	// reader fail on the same condition; the chain itself is still intact.
	if r.position() != end {
		for _, e := range indexed {
			e.pool.offsets.remove(e.id)
		}
		if err := c.checkpointFailure(fmt.Errorf("checkpoint at %d: constant pools end at %d, but the event size %d says it ends at %d", start, r.position(), size, end)); err != nil {
			return 0, err
		}
	}
	return int(nextOffsetDelta), nil
}

// VIREL native state-snapshot flags (spec §4.4).
const (
	snapshotFlush       = 0x01
	snapshotTypeSummary = 0x80
)

// skipTypeSummary skips a native state snapshot's type summary:
// summaryVersion (1), a count, then that many typeId, emittedCount varint
// pairs. The summary is an index; the pools that follow are what this parser
// reads.
func skipTypeSummary(r *reader, start, end int) error {
	version := r.readVarint()
	if r.err != nil {
		return r.err
	}
	if version != 1 {
		return fmt.Errorf("state snapshot at %d: unsupported type summary version %d", start, version)
	}
	count := r.readVarint()
	if r.err != nil {
		return r.err
	}
	// Each pair takes at least two bytes. Divided, not doubled: 2*count
	// overflows for a count of 2^62 or more and would pass as negative.
	if count < 0 || count > int64(end-r.position())/2 {
		return fmt.Errorf("state snapshot at %d: implausible type summary count %d", start, count)
	}
	r.skipVarints(int(2 * count))
	return r.err
}

// maxZeroTypeIDs bounds the workaround for a JMC writer bug that emits zero
// type IDs in checkpoints.
const maxZeroTypeIDs = 1024

// readConstantPool reads the entries of one constant pool of a checkpoint,
// recording where each entry starts. end is the exclusive end offset of the
// enclosing checkpoint event; every entry has to lie within it. The entries it
// newly indexes are appended to indexed.
func (c *chunkParser) readConstantPool(r *reader, end int, indexed *[]indexedEntry) error {
	var typeID int64
	for i := 0; ; i++ {
		typeID = r.readVarint()
		if r.err != nil {
			return r.err
		}
		// Skip zero type IDs, which the JMC JFR writer is known to emit.
		if typeID != 0 {
			break
		}
		if i >= maxZeroTypeIDs {
			return fmt.Errorf("more than %d zero type ids", maxZeroTypeIDs)
		}
	}
	count := r.readVarint()
	if r.err != nil {
		return r.err
	}
	if count < 0 || count > int64(end-r.position()) {
		return fmt.Errorf("constant pool %d declares an implausible entry count %d", typeID, count)
	}
	class := c.md.Class(typeID)
	if class == nil {
		return fmt.Errorf("constant pool type %d is not declared in the chunk metadata", typeID)
	}
	pool := c.pools.addOrGet(typeID, int(count))
	for i := int64(0); i < count; i++ {
		id := r.readVarint()
		if r.err != nil {
			return r.err
		}
		offset := r.position()
		if err := c.skipConstant(r, class); err != nil {
			return fmt.Errorf("constant pool %s, index %d: %w", class.Name, id, err)
		}
		if r.position() > end {
			return fmt.Errorf("constant pool %s, index %d: entry runs past the checkpoint event", class.Name, id)
		}
		if pool.addOffset(id, offset) {
			*indexed = append(*indexed, indexedEntry{pool, id})
		}
	}
	return nil
}

func (c *chunkParser) readEvents(fn EventFunc) error {
	r := newReader(c.data)
	c.headerSize = c.header.HeaderSize()

	size := int64(c.header.Size)
	pos := int64(c.headerSize)
	for pos < size {
		r.err = nil
		r.seek(int(pos))
		if r.err != nil {
			return r.err
		}
		eventSize := r.readVarint()
		if r.err != nil {
			// The chunk ends inside an event's size. Nothing after this point can
			// be framed, so this is fatal, not recoverable: ending the chunk here
			// quietly would return a part of the recording as all of it.
			return fmt.Errorf("the size of the event at %d cannot be read; the chunk is damaged or cut short: %w", pos, r.err)
		}
		if eventSize <= 0 {
			// Padding between events; resynchronise on the next byte.
			pos = int64(r.position())
			continue
		}
		if eventSize > size-pos {
			// The event runs past the chunk boundary: fatal, as above.
			return fmt.Errorf("the event at %d has size %d and runs past the end of the chunk (%d bytes)", pos, eventSize, size)
		}
		eventType := r.readVarint()
		if r.err != nil {
			return fmt.Errorf("the type of the event at %d cannot be read; the chunk is damaged or cut short: %w", pos, r.err)
		}
		// Type IDs 0 and 1 are the metadata and checkpoint events, which are
		// read separately.
		if eventType > 1 {
			if err := c.readEvent(r, eventType, eventSize, fn); err != nil {
				return err
			}
		}
		pos += eventSize
	}
	return nil
}

func (c *chunkParser) readEvent(r *reader, typeID int64, size int64, fn EventFunc) error {
	class := c.md.Class(typeID)
	if class == nil {
		return c.recoverable(fmt.Errorf("event at %d: type %d is not declared in the chunk metadata", r.position(), typeID))
	}
	if c.opts.OnEventHeader != nil && (c.opts.HeaderFilter == nil || c.opts.HeaderFilter(class)) {
		startTime := int64(NoStartTime)
		if !c.opts.headerWithoutStartTime {
			startTime = c.peekStartTime(r, class)
		}
		header := EventHeader{Type: class, Size: size, StartTime: startTime, Chunk: c.info}
		if err := c.opts.OnEventHeader(header); err != nil {
			return &handlerError{err}
		}
	}
	if c.opts.TypeFilter != nil && !c.opts.TypeFilter(class) {
		return nil
	}
	if c.opts.ReuseValues {
		c.arena = c.arenaFor(class)
		c.arena.reset()
	}
	values, err := c.readValue(r, class, 0)
	// The arena is only current while the event is being decoded: anything the
	// handler resolves afterwards allocates normally.
	c.arena = nil
	if err != nil {
		return c.recoverable(fmt.Errorf("event %s: %w", class.Name, err))
	}
	m, ok := values.(map[string]any)
	if !ok {
		return c.recoverable(fmt.Errorf("event %s: unexpected non-complex event value", class.Name))
	}
	event := &c.event
	if !c.opts.ReuseValues {
		event = &Event{}
	}
	event.Type, event.Values, event.Chunk = class, m, c.info
	if err := fn(event); err != nil {
		return &handlerError{err}
	}
	return nil
}

// handlerError carries an error raised by the caller's event handler so that
// the parser can tell it apart from its own decoding errors and pass it back
// unchanged.
type handlerError struct{ err error }

func (e *handlerError) Error() string { return e.err.Error() }

func (e *handlerError) Unwrap() error { return e.err }

// recoverable reports a problem the parser can resynchronise from. It returns
// nil when parsing should continue.
func (c *chunkParser) recoverable(err error) error {
	if c.opts.OnError != nil {
		return c.opts.OnError(err)
	}
	return nil
}

// compressionMagics maps the leading bytes of the container formats a JFR file
// is commonly wrapped in to a hint for the user.
var compressionMagics = []struct {
	magic []byte
	label string
	hint  string
}{
	{[]byte{0x04, 0x22, 0x4d, 0x18}, "LZ4", "decompress with: lz4 -d <file>"},
	{[]byte{0x1f, 0x8b}, "gzip", "decompress with: gzip -d <file>"},
	{[]byte{0x28, 0xb5, 0x2f, 0xfd}, "zstd", "decompress with: zstd -d <file>"},
}

// checkMagic validates the JFR chunk magic and turns a well-known compression
// header into an actionable error.
func checkMagic(data []byte, name string, offset int) error {
	if len(data) >= 4 && data[0] == 'F' && data[1] == 'L' && data[2] == 'R' && data[3] == 0 {
		return nil
	}
	if isNativeMagic(data) {
		return nil
	}
	if offset == 0 {
		for _, cm := range compressionMagics {
			if len(data) >= len(cm.magic) && string(data[:len(cm.magic)]) == string(cm.magic) {
				return fmt.Errorf("%s: file is %s-compressed and cannot be parsed directly; %s", name, cm.label, cm.hint)
			}
		}
	}
	n := len(data)
	if n > 4 {
		n = 4
	}
	return fmt.Errorf("%s: invalid JFR magic number %q at offset %d", name, data[:n], offset)
}

// isNativeMagic reports whether data starts with the magic of a VIREL native
// chunk, "VIRL".
func isNativeMagic(data []byte) bool {
	return len(data) >= 4 && data[0] == 'V' && data[1] == 'I' && data[2] == 'R' && data[3] == 'L'
}
