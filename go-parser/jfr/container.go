package jfr

import (
	"bytes"
	"compress/gzip"
	"encoding/binary"
	"errors"
	"fmt"
	"hash/crc32"
	"io"
	"math"
	"sort"
	"strings"
)

// A VIREL container
// (https://github.com/btraceio/virel/blob/main/doc/TraceContainerFormat.md §3,
// draft 0.1) is a format-agnostic framed file:
// a 32-byte header, then self-describing records that carry the bytes of one or
// more streams. A parser opened on a container parses its complete "virel" and
// "jfr" streams, concatenated in stream id order. Same reader as the Java
// parser's io.jafar.parser.api.VirelContainer.

// containerSignature is the first 8 bytes of a VIREL container.
var containerSignature = []byte{'V', 'I', 'R', 'C', '\r', '\n', 0x1A, '\n'}

const (
	// ContainerMajor is the container major this parser reads.
	ContainerMajor = 0

	containerHeaderSize = 32
	recordHeaderSize    = 56

	recordKindStream   = 1
	recordKindData     = 2
	recordKindManifest = 3
	recordKindEnd      = 4

	recordFlagStreamEnd  = 1
	recordFlagPayloadCRC = 2

	recordStateOpen   = 0xFF
	recordStateClosed = 0x00
)

// containerChunkFormats are the stream formats a parser reads as chunks.
var containerChunkFormats = [...]string{"virel", "jfr"}

// repeatableKeys may occur more than once in a stream descriptor (§3.4).
var repeatableKeys = map[string]bool{"clock-anchor": true, "derived-from": true}

var castagnoli = crc32.MakeTable(crc32.Castagnoli)

func crc32c(b []byte) uint32 { return crc32.Checksum(b, castagnoli) }

// IsContainer reports whether data starts with the VIREL container signature.
func IsContainer(data []byte) bool {
	return len(data) >= len(containerSignature) && bytes.Equal(data[:len(containerSignature)], containerSignature)
}

// Container is a VIREL container read into memory: its header and the streams
// its records carry. Damaged records are skipped by scanning for the next valid
// record (§3.7); what was skipped is reported, not fatal.
type Container struct {
	// Minor is the container minor version.
	Minor int
	// ID is the container id from the header.
	ID int64
	// Clean reports whether the container ends with a valid END record at the
	// end of the file.
	Clean bool
	// DamagedSpans are the [start, end) byte ranges skipped while looking for
	// the next valid record.
	DamagedSpans [][2]int64
	// Errors lists the problems found in records that were otherwise read, such
	// as a payload CRC mismatch or an END record whose manifest offset names no
	// MANIFEST record, each once.
	Errors []string
	// Streams are the container's streams in stream id order. Stream and
	// ChunkStreams read this slice: a caller that changes it changes what they
	// return.
	Streams []*Stream

	data []byte

	headerScanValid bool
	headerScanFrom  int
	headerScanAt    int
}

// Stream is one stream of a container: its descriptor and its DATA records.
type Stream struct {
	// ID is the stream id.
	ID int64

	keys   map[string][]string
	order  []string
	data   []*containerRecord
	errors []string
	buf    []byte
}

type containerRecord struct {
	offset       int64
	kind         int
	streamID     int64
	sequence     int64
	flags        int
	payloadStart int
	payloadEnd   int
	headerSize   int
	truncated    bool
	crcOK        bool
}

// ReadContainer reads a VIREL container held in memory. The slice is retained.
func ReadContainer(data []byte) (*Container, error) {
	if !IsContainer(data) {
		return nil, fmt.Errorf("not a VIREL container: no VIRC signature")
	}
	if len(data) < containerHeaderSize {
		return nil, fmt.Errorf("VIREL container header cut short: %d byte(s)", len(data))
	}
	be := binary.BigEndian
	major := int(be.Uint16(data[8:]))
	c := &Container{data: data}
	c.Minor = int(be.Uint16(data[10:]))
	headerSize := int(be.Uint16(data[12:]))
	c.ID = int64(be.Uint64(data[16:]))
	if major != ContainerMajor {
		return nil, fmt.Errorf("VIREL container major %d is not supported; only major %d is read", major, ContainerMajor)
	}
	if headerSize < containerHeaderSize || headerSize > len(data) {
		return nil, fmt.Errorf("VIREL container: bad header size %d", headerSize)
	}
	if be.Uint32(data[headerSize-4:]) != crc32c(data[:headerSize-4]) {
		return nil, fmt.Errorf("VIREL container: header CRC mismatch")
	}
	records := c.walk(headerSize)
	c.Clean = len(records) > 0 && c.isEnd(records, len(records)-1)
	c.collectStreams(records)
	return c, nil
}

// isEnd reports whether records[i] is a valid END record (§3.3.1): CLOSED and
// intact, stream id 0, a 56-byte header and an 8-byte payload, and nothing
// after it. Its payload names the offset of the MANIFEST record, which
// immediately precedes END, or 0. The manifest is not read, so an offset that
// names no MANIFEST record there does not make the container unclean; it is
// listed in Errors, as the spec asks of a manifest that disagrees with the
// records (§3.5). Same check as the Java parser's VirelContainer.isEnd.
func (c *Container) isEnd(records []*containerRecord, i int) bool {
	r := records[i]
	if r.kind != recordKindEnd || r.truncated || !r.crcOK || r.streamID != 0 ||
		r.headerSize != recordHeaderSize || r.payloadEnd-r.payloadStart != 8 || r.payloadEnd != len(c.data) {
		return false
	}
	manifest := int64(binary.BigEndian.Uint64(c.data[r.payloadStart:]))
	if manifest != 0 {
		var prior *containerRecord
		if i > 0 {
			prior = records[i-1]
		}
		if prior == nil || prior.kind != recordKindManifest || prior.offset != manifest {
			before := "none"
			if prior != nil {
				before = fmt.Sprintf("kind %d @%d", prior.kind, prior.offset)
			}
			c.Errors = append(c.Errors, fmt.Sprintf("END record @%d names a MANIFEST record @%d, but the record before it is %s", r.offset, manifest, before))
		}
	}
	return true
}

// Stream returns the stream with the given id, or nil.
func (c *Container) Stream(id int64) *Stream {
	for _, s := range c.Streams {
		if s.ID == id {
			return s
		}
	}
	return nil
}

// ChunkStreams returns the streams a parser reads as chunks: format "virel" or
// "jfr", without message framing.
func (c *Container) ChunkStreams() []*Stream {
	var out []*Stream
	for _, s := range c.Streams {
		if s.isChunkStream() {
			out = append(out, s)
		}
	}
	return out
}

func (s *Stream) isChunkStream() bool {
	f := s.Format()
	for _, cf := range containerChunkFormats {
		if f == cf {
			return !s.MessageFraming()
		}
	}
	return false
}

// Get returns the first value of a descriptor key, or "" if absent.
func (s *Stream) Get(key string) string {
	if v := s.keys[key]; len(v) > 0 {
		return v[0]
	}
	return ""
}

// Descriptor returns every descriptor key and its values, keys in first-seen
// order.
func (s *Stream) Descriptor() (keys []string, values map[string][]string) {
	values = make(map[string][]string, len(s.keys))
	for k, v := range s.keys {
		values[k] = append([]string(nil), v...)
	}
	return append([]string(nil), s.order...), values
}

// Format returns the stream's "format" descriptor value.
func (s *Stream) Format() string { return s.Get("format") }

// Label returns the stream's "label" descriptor value.
func (s *Stream) Label() string { return s.Get("label") }

// ContentEncoding returns the stream's content encoding, "identity" if unset.
func (s *Stream) ContentEncoding() string {
	if e := s.Get("content-encoding"); e != "" {
		return e
	}
	return "identity"
}

// MessageFraming reports whether the stream uses message record framing.
func (s *Stream) MessageFraming() bool { return s.Get("record-framing") == "message" }

// Records returns the number of DATA records of the stream.
func (s *Stream) Records() int { return len(s.data) }

// Bytes returns the number of payload bytes of the stream's DATA records.
func (s *Stream) Bytes() int64 {
	var n int64
	for _, r := range s.data {
		n += int64(r.payloadEnd - r.payloadStart)
	}
	return n
}

// MaxListedGaps is the most sequence numbers Gaps lists.
const MaxListedGaps = 1000

// Gaps returns the sequence numbers missing below the highest one seen, at
// most the first MaxListedGaps. A sequence number is 32 bits, so a single
// damaged or hostile record can open a gap of 4 billion numbers; the list stops
// at the cap, and Missing counts all of them.
func (s *Stream) Gaps() []int64 {
	var out []int64
	expected := int64(0)
	for _, q := range s.distinctSequences() {
		for ; expected < q && len(out) < MaxListedGaps; expected++ {
			out = append(out, expected)
		}
		if len(out) == MaxListedGaps {
			break
		}
		expected = q + 1
	}
	return out
}

// Missing returns how many sequence numbers are missing below the highest one
// seen.
func (s *Stream) Missing() int64 {
	seqs := s.distinctSequences()
	if len(seqs) == 0 {
		return 0
	}
	return seqs[len(seqs)-1] + 1 - int64(len(seqs))
}

// distinctSequences returns the DATA sequence numbers, ascending, each once.
func (s *Stream) distinctSequences() []int64 {
	seqs := make([]int64, 0, len(s.data))
	for _, r := range s.data {
		seqs = append(seqs, r.sequence)
	}
	sort.Slice(seqs, func(i, j int) bool { return seqs[i] < seqs[j] })
	n := 0
	for i, q := range seqs {
		if i == 0 || q != seqs[n-1] {
			seqs[n] = q
			n++
		}
	}
	return seqs[:n]
}

// Complete reports whether the stream holds sequences 0..n without gaps or
// duplicates, no record is truncated or fails its CRC, and the last carries
// STREAM_END (§3.4).
func (s *Stream) Complete() bool {
	if len(s.data) == 0 {
		return false
	}
	// Sorted, the records are complete exactly when the i-th carries sequence
	// i: a gap or a repeat breaks that at the first place it occurs.
	recs := s.bySequence()
	for i, r := range recs {
		if r.sequence != int64(i) || r.truncated || !r.crcOK {
			return false
		}
	}
	return recs[len(recs)-1].flags&recordFlagStreamEnd != 0
}

// Errors lists the problems found in the stream's STREAM and DATA records.
func (s *Stream) Errors() []string { return append([]string(nil), s.errors...) }

func (s *Stream) bySequence() []*containerRecord {
	recs := append([]*containerRecord(nil), s.data...)
	sort.SliceStable(recs, func(i, j int) bool { return recs[i].sequence < recs[j].sequence })
	return recs
}

// Extract returns the stream's payload bytes in sequence order, as stored.
func (s *Stream) Extract() []byte {
	out := make([]byte, 0, s.Bytes())
	for _, r := range s.bySequence() {
		out = append(out, s.buf[r.payloadStart:r.payloadEnd]...)
	}
	return out
}

// MaxDecodedBytes is the most bytes DecodedBytes decodes a stream to: 1 GiB
// by default. A gzip stream can expand about a thousandfold, so a small
// hostile record would otherwise exhaust memory. Same default as the Java
// parser's VirelContainer.maxDecodedBytes().
var MaxDecodedBytes int64 = 1 << 30

// EncodingSupported reports whether DecodedBytes can undo the stream's content
// encoding: identity or gzip.
func (s *Stream) EncodingSupported() bool {
	enc := s.ContentEncoding()
	return enc == "identity" || enc == "gzip"
}

// DecodedBytes returns the stream's bytes with its content encoding removed,
// at most MaxDecodedBytes of them; see DecodedBytesLimit.
func (s *Stream) DecodedBytes() ([]byte, error) {
	return s.DecodedBytesLimit(MaxDecodedBytes)
}

// DecodedBytesLimit returns the stream's bytes with its content encoding
// removed. identity and gzip are supported. Decompression stops with an error
// once the output exceeds limit bytes; math.MaxInt64 means no limit.
func (s *Stream) DecodedBytesLimit(limit int64) ([]byte, error) {
	return s.decode(s.Extract(), limit, false)
}

// decode undoes the content encoding of raw. cut says the bytes may end
// early, as a run before a gap does: gzip output is then kept up to where the
// input stops.
func (s *Stream) decode(raw []byte, limit int64, cut bool) ([]byte, error) {
	switch enc := s.ContentEncoding(); enc {
	case "identity":
		return raw, nil
	case "gzip":
		zr, err := gzip.NewReader(bytes.NewReader(raw))
		if err != nil {
			return nil, fmt.Errorf("stream %d: %w", s.ID, err)
		}
		defer zr.Close()
		// limit+1 below must not overflow: math.MaxInt64 ("no limit") read nothing, without an
		// error. A negative limit allows no byte.
		limit = min(max(limit, 0), math.MaxInt64-1)
		out, err := io.ReadAll(io.LimitReader(zr, limit+1))
		if err != nil && !(cut && errors.Is(err, io.ErrUnexpectedEOF)) {
			return nil, fmt.Errorf("stream %d: %w", s.ID, err)
		}
		if int64(len(out)) > limit {
			return nil, fmt.Errorf("stream %d: gzip content decodes to more than %d bytes (MaxDecodedBytes)", s.ID, limit)
		}
		return out, nil
	default:
		return nil, fmt.Errorf("stream %d: content-encoding %s is not supported (identity, gzip)", s.ID, enc)
	}
}

// Run is a run of a stream's surviving DATA records: consecutive sequence
// numbers, no gap inside; see Stream.Runs.
type Run struct {
	stream  *Stream
	records []*containerRecord
}

// Runs returns the runs of the stream's surviving DATA records, in sequence
// order (§3.7: "An incomplete stream extracts as the surviving records'
// payloads in order, with its gaps reported"). A gap starts a new run, and so
// does the record after one cut short. A record that fails its payload CRC is
// left out, as a gap. Of repeated sequence numbers the first record in file
// order is used. A complete stream is a single run equal to Extract. Same
// rule as the Java parser's VirelContainer.Stream.runs.
func (s *Stream) Runs() []*Run {
	var out []*Run
	var cur []*containerRecord
	for _, r := range s.bySequence() {
		if !r.crcOK {
			continue
		}
		if n := len(cur); n > 0 {
			prev := cur[n-1]
			if r.sequence == prev.sequence {
				continue // a repeat: the first one stays
			}
			if r.sequence != prev.sequence+1 || prev.truncated {
				out = append(out, &Run{stream: s, records: cur})
				cur = nil
			}
		}
		cur = append(cur, r)
	}
	if len(cur) > 0 {
		out = append(out, &Run{stream: s, records: cur})
	}
	return out
}

// FirstSequence is the sequence number of the run's first record; 0 when the
// run starts the stream.
func (r *Run) FirstSequence() int64 { return r.records[0].sequence }

// LastSequence is the sequence number of the run's last record.
func (r *Run) LastSequence() int64 { return r.records[len(r.records)-1].sequence }

// EndsStream reports whether the run's last record carries STREAM_END and is
// not cut short.
func (r *Run) EndsStream() bool {
	last := r.records[len(r.records)-1]
	return last.flags&recordFlagStreamEnd != 0 && !last.truncated
}

// Extract returns the run's payload bytes in sequence order, as stored.
func (r *Run) Extract() []byte {
	var out []byte
	for _, rec := range r.records {
		out = append(out, r.stream.buf[rec.payloadStart:rec.payloadEnd]...)
	}
	return out
}

// DecodedBytesLimit returns the run's bytes with the stream's content
// encoding undone, at most limit of them. gzip can be decoded only from the
// start of the stream, so only a run with FirstSequence 0 decodes; if the run
// ends before the gzip data does, the output up to there is returned.
func (r *Run) DecodedBytesLimit(limit int64) ([]byte, error) {
	if enc := r.stream.ContentEncoding(); enc != "identity" && r.FirstSequence() != 0 {
		return nil, fmt.Errorf("stream %d: a %s run that starts at sequence %d, after a gap, cannot be decoded",
			r.stream.ID, enc, r.FirstSequence())
	}
	return r.stream.decode(r.Extract(), limit, !r.EndsStream())
}

func (r *Run) String() string {
	return fmt.Sprintf("sequences %d..%d", r.FirstSequence(), r.LastSequence())
}

func (s *Stream) String() string {
	var b strings.Builder
	fmt.Fprintf(&b, "stream %d: format=%s", s.ID, nullable(s.Format()))
	if l := s.Label(); l != "" {
		fmt.Fprintf(&b, " label=%s", l)
	}
	fmt.Fprintf(&b, " records=%d bytes=%d complete=%t", s.Records(), s.Bytes(), s.Complete())
	if m := s.Missing(); m > 0 {
		gaps := s.Gaps()
		cut := len(gaps) > 10
		if cut {
			gaps = gaps[:10]
		}
		fmt.Fprintf(&b, " gaps=%v", gaps)
		if cut || m > MaxListedGaps {
			fmt.Fprintf(&b, " (%d missing)", m)
		}
	}
	if len(s.errors) > 0 {
		fmt.Fprintf(&b, " errors=%v", s.errors)
	}
	return b.String()
}

func nullable(s string) string {
	if s == "" {
		return "null"
	}
	return s
}

// walk reads the records from start, scanning past damage for the next valid
// record (§3.3, §3.7).
func (c *Container) walk(start int) []*containerRecord {
	var out []*containerRecord
	p := start
	for p < len(c.data) {
		r := c.recordAt(p)
		if r == nil {
			// The record recovery re-attaches at is the one the scan found:
			// reading it again would check its payload CRC, and report a
			// mismatch, a second time.
			q := p + 1
			for {
				q = c.nextMagic(q)
				if q < 0 {
					break
				}
				if r = c.recordAt(q); r != nil {
					break
				}
				q++
			}
			next := len(c.data)
			if q >= 0 {
				next = q
			}
			c.DamagedSpans = append(c.DamagedSpans, [2]int64{int64(p), int64(next)})
			if r == nil {
				break
			}
		}
		out = append(out, r)
		p = r.payloadEnd
	}
	return out
}

func (c *Container) nextMagic(from int) int {
	if i := bytes.Index(c.data[from:], []byte("VREC")); i >= 0 {
		return from + i
	}
	return -1
}

// nextHeader returns the offset of the first record header at or after from
// whose magic and static CRC are valid, or -1. The last answer is kept, so
// that the OPEN candidates of one damaged span share one scan.
func (c *Container) nextHeader(from int) int {
	if c.headerScanValid && from >= c.headerScanFrom && (c.headerScanAt < 0 || from <= c.headerScanAt) {
		return c.headerScanAt
	}
	q := from
	for {
		q = c.nextMagic(q)
		if q < 0 {
			break
		}
		if q+recordHeaderSize <= len(c.data) && binary.BigEndian.Uint32(c.data[q+16:]) == crc32c(c.data[q:q+16]) {
			break
		}
		q++
	}
	c.headerScanValid, c.headerScanFrom, c.headerScanAt = true, from, q
	return q
}

// recordAt decodes the record at pos, or returns nil if no valid record
// header starts there.
func (c *Container) recordAt(p int) *containerRecord {
	d := c.data
	if p+recordHeaderSize > len(d) {
		return nil
	}
	be := binary.BigEndian
	if string(d[p:p+4]) != "VREC" {
		return nil
	}
	if be.Uint32(d[p+16:]) != crc32c(d[p:p+16]) {
		return nil
	}
	r := &containerRecord{offset: int64(p), crcOK: true}
	r.kind = int(be.Uint16(d[p+4:]))
	headerSize := int(be.Uint16(d[p+6:]))
	r.streamID = int64(be.Uint32(d[p+8:]))
	r.sequence = int64(be.Uint32(d[p+12:]))
	state := d[p+20]
	r.flags = int(d[p+21])
	length := int64(be.Uint64(d[p+24:]))
	payloadCRC := be.Uint32(d[p+48:])
	if headerSize < recordHeaderSize || p+headerSize > len(d) {
		return nil
	}
	r.headerSize = headerSize
	r.payloadStart = p + headerSize
	switch state {
	case recordStateClosed:
		// The dynamic CRC covers bytes 20..51 as written with state = CLOSED.
		if be.Uint32(d[p+52:]) != crc32c(d[p+20:p+52]) {
			return nil // a torn read, or damage
		}
		// Compared without adding: offset + length overflows for a length
		// near 2^63.
		r.truncated = length < 0 || length > int64(len(d)-r.payloadStart)
		if r.truncated {
			r.payloadEnd = len(d)
		} else {
			r.payloadEnd = r.payloadStart + int(length)
		}
	case recordStateOpen:
		// An OPEN record is valid only as the last record (§3.7): its payload
		// runs to the end of the file. One with a valid record header after it
		// is damage, and recovery re-attaches at that header.
		if c.nextHeader(r.payloadStart) >= 0 {
			return nil
		}
		r.payloadEnd = len(d)
		r.truncated = true
	default:
		return nil
	}
	if state == recordStateClosed && !r.truncated && r.flags&recordFlagPayloadCRC != 0 {
		r.crcOK = crc32c(d[r.payloadStart:r.payloadEnd]) == payloadCRC
		if !r.crcOK {
			c.Errors = append(c.Errors, fmt.Sprintf("payload CRC mismatch: record @%d stream %d seq %d", p, r.streamID, r.sequence))
		}
	}
	return r
}

// collectStreams groups the records by stream (§3.4).
func (c *Container) collectStreams(records []*containerRecord) {
	byID := make(map[int64]*Stream)
	get := func(id int64) *Stream {
		s := byID[id]
		if s == nil {
			s = &Stream{ID: id, keys: make(map[string][]string), buf: c.data}
			byID[id] = s
			c.Streams = append(c.Streams, s)
		}
		return s
	}
	for _, r := range records {
		switch r.kind {
		case recordKindStream:
			st := get(r.streamID)
			if r.truncated || !r.crcOK {
				st.errors = append(st.errors, fmt.Sprintf("damaged STREAM record @%d", r.offset))
				continue
			}
			keys, entries, err := decodeDescriptor(c.data[r.payloadStart:r.payloadEnd])
			if err != nil {
				st.errors = append(st.errors, fmt.Sprintf("bad descriptor @%d: %v", r.offset, err))
				continue
			}
			first := len(st.keys) == 0
			for _, k := range keys {
				v := entries[k]
				if k == "record-framing" && !first {
					st.errors = append(st.errors, "record-framing outside the first STREAM record")
				}
				if prior, ok := st.keys[k]; ok && !repeatableKeys[k] {
					if prior[0] != v[0] {
						st.errors = append(st.errors, "add-only violation: key "+k+" changed")
					}
					continue
				}
				if _, ok := st.keys[k]; !ok {
					st.order = append(st.order, k)
				}
				st.keys[k] = append(st.keys[k], v...)
			}
		case recordKindData:
			st := get(r.streamID)
			if len(st.keys) == 0 {
				st.errors = append(st.errors, fmt.Sprintf("DATA before STREAM (seq %d)", r.sequence))
			}
			st.data = append(st.data, r)
		}
	}
	sort.SliceStable(c.Streams, func(i, j int) bool { return c.Streams[i].ID < c.Streams[j].ID })
}

// decodeDescriptor decodes a STREAM record payload: a count, then that many
// length-prefixed key and value pairs.
func decodeDescriptor(d []byte) ([]string, map[string][]string, error) {
	r := newReader(d)
	count := r.readVarint()
	if r.err != nil {
		return nil, nil, fmt.Errorf("varint past end")
	}
	var keys []string
	out := make(map[string][]string)
	next := func() (string, error) {
		n := r.readVarint()
		if r.err != nil {
			return "", fmt.Errorf("varint past end")
		}
		if n < 0 || n > int64(r.remaining()) {
			return "", fmt.Errorf("length past end")
		}
		v := string(r.data[r.pos : r.pos+int(n)])
		r.pos += int(n)
		return v, nil
	}
	for i := int64(0); i < count; i++ {
		k, err := next()
		if err != nil {
			return nil, nil, err
		}
		v, err := next()
		if err != nil {
			return nil, nil, err
		}
		if _, ok := out[k]; !ok {
			keys = append(keys, k)
		}
		out[k] = append(out[k], v)
	}
	if r.pos != len(d) {
		return nil, nil, fmt.Errorf("trailing bytes in descriptor")
	}
	return keys, out, nil
}

// maxDecodedTotal is the most bytes the gzip streams of one container decode
// to together: MaxDecodedBytes bounds each, and a small file can hold many. The
// Java parser's limit for a container's streams, 2 GiB less 8 bytes. A variable
// for the tests.
var maxDecodedTotal int64 = math.MaxInt32 - 8

// skippedStreams describes the streams left out of a container, for the error
// when it holds nothing readable: the first few in words, the rest as a count.
// A small container can declare 100,000 streams.
type skippedStreams struct {
	listed []string
	count  int
}

func (k *skippedStreams) add(s *Stream, why string) {
	if k.count++; k.count <= 10 {
		k.listed = append(k.listed, s.String()+why)
	}
}

func (k *skippedStreams) String() string {
	if k.count == 0 {
		return ""
	}
	msg := ": " + strings.Join(k.listed, "; ")
	if more := k.count - len(k.listed); more > 0 {
		msg += fmt.Sprintf("; and %d more", more)
	}
	return msg
}

// containerChunkStreams returns the decoded bytes of the container's complete
// chunk streams, concatenated in stream id order, and the end offset of each
// stream in them: a chunk is read within its own stream, so an unterminated
// streaming chunk at the end of one stream does not run into the next. Streams
// that are not chunk streams, are incomplete, or are in a content encoding that
// is unsupported or does not decode are left out; a container with none is an
// error. A complete stream that holds no chunk (one ended before its first
// chunk) counts: such a container is an empty recording.
func containerChunkStreams(c *Container, name string, diagnose func(string, ...any)) ([]byte, []int, []bool, error) {
	var out []byte
	var ends []int
	var recovered []bool
	var skipped skippedStreams
	decoded := int64(0)
	// charge counts the bytes s decoded to against maxDecodedTotal.
	charge := func(s *Stream, n int) error {
		if s.ContentEncoding() == "identity" {
			return nil // no larger than the file
		}
		if decoded += int64(n); decoded > maxDecodedTotal {
			return fmt.Errorf("VIREL container %s: its gzip streams decode to more than %d bytes together", name, maxDecodedTotal)
		}
		return nil
	}
	add := func(b []byte, rec bool) bool {
		if len(b) == 0 {
			return false
		}
		out = append(out, b...)
		ends = append(ends, len(out))
		recovered = append(recovered, rec)
		return true
	}
	// a complete stream that decodes, even to no bytes (a stream ended before its first chunk:
	// an empty recording), makes the container readable
	complete := false
	for _, s := range c.Streams {
		if !s.isChunkStream() {
			skipped.add(s, "")
			continue
		}
		if !s.EncodingSupported() {
			skipped.add(s, fmt.Sprintf(" (content-encoding %s)", s.ContentEncoding()))
			continue
		}
		if s.Complete() {
			b, err := s.DecodedBytes()
			if err != nil {
				skipped.add(s, fmt.Sprintf(" (%v)", err))
				continue
			}
			if err := charge(s, len(b)); err != nil {
				return nil, nil, nil, err
			}
			add(b, false)
			complete = true
			continue
		}
		runs := s.Runs()
		diagnose("VIREL container %s: %s is incomplete; reading the chunks in its %d surviving run(s)", name, s, len(runs))
		any := false
		for _, run := range runs {
			b, err := run.DecodedBytesLimit(MaxDecodedBytes)
			if err != nil {
				diagnose("VIREL container %s: stream %d, %s: not parsed: %v", name, s.ID, run, err)
				continue
			}
			if err := charge(s, len(b)); err != nil {
				return nil, nil, nil, err
			}
			any = add(b, true) || any
		}
		if !any {
			skipped.add(s, " (no run decodes)")
		}
	}
	if len(out) == 0 && !complete {
		return nil, nil, nil, fmt.Errorf("VIREL container %s holds no readable virel or jfr stream%s", name, skipped.String())
	}
	return out, ends, recovered, nil
}

// Container returns the VIREL container the parser reads, or nil when its data
// is a chunk sequence. The container is read on the first walk.
func (p *Parser) Container() *Container { return p.container }

// openContainer replaces a container's bytes with its chunk streams, once.
func (p *Parser) openContainer() error {
	if p.container != nil || !IsContainer(p.data) {
		return nil
	}
	c, err := ReadContainer(p.data)
	if err != nil {
		return fmt.Errorf("%s: %w", p.name, err)
	}
	chunks, ends, recovered, err := containerChunkStreams(c, p.name, func(f string, a ...any) {
		if p.Diagnostics != nil {
			p.Diagnostics(fmt.Sprintf(f, a...))
		}
	})
	if err != nil {
		return err
	}
	p.container = c
	p.data = chunks
	p.streamEnds = ends
	p.streamRecovered = recovered
	return nil
}
