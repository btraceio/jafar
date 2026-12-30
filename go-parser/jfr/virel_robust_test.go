package jfr

import (
	"bytes"
	"compress/gzip"
	"encoding/binary"
	"math"
	"reflect"
	"strings"
	"testing"
	"time"
)

// Damaged, hostile or unusual VIREL inputs: the reader neither crashes nor
// exhausts memory, and the parser reads every chunk and stream it can (VIREL
// spec §3.4, §3.7, §3.9.4, §3.9.5; https://github.com/btraceio/virel,
// doc/TraceContainerFormat.md). The same cases as the Java parser's
// VirelChunkFramingTest and VirelContainerRobustnessTest.

// vircBuilder writes a container record by record, including records no
// conforming writer produces.
type vircBuilder struct{ b []byte }

func newVirc() *vircBuilder {
	h := make([]byte, 32)
	copy(h, containerSignature)
	binary.BigEndian.PutUint16(h[10:], 1)  // minor
	binary.BigEndian.PutUint16(h[12:], 32) // header size
	binary.BigEndian.PutUint32(h[28:], crc32c(h[:28]))
	return &vircBuilder{b: h}
}

func (v *vircBuilder) stream(id uint32, kv ...string) *vircBuilder {
	d := appendVarint(nil, int64(len(kv)/2))
	for _, s := range kv {
		d = appendVarint(d, int64(len(s)))
		d = append(d, s...)
	}
	return v.record(recordKindStream, id, 0, 0, d, -1, false)
}

func (v *vircBuilder) data(id, seq uint32, last bool, payload []byte) *vircBuilder {
	flags := 0
	if last {
		flags = recordFlagStreamEnd
	}
	return v.record(recordKindData, id, seq, flags, payload, -1, false)
}

func (v *vircBuilder) end() *vircBuilder {
	// The payload is the MANIFEST offset; 0 = no manifest (§3.3.1).
	return v.record(recordKindEnd, 0, 0, 0, make([]byte, 8), -1, false)
}

// raw appends bytes as they are, e.g. damage.
func (v *vircBuilder) raw(b []byte) *vircBuilder {
	v.b = append(v.b, b...)
	return v
}

func (v *vircBuilder) record(kind int, id, seq uint32, flags int, payload []byte, length int64, open bool) *vircBuilder {
	h := make([]byte, 56)
	copy(h, "VREC")
	be := binary.BigEndian
	be.PutUint16(h[4:], uint16(kind))
	be.PutUint16(h[6:], 56)
	be.PutUint32(h[8:], id)
	be.PutUint32(h[12:], seq)
	be.PutUint32(h[16:], crc32c(h[:16]))
	if open {
		h[20] = recordStateOpen
	}
	h[21] = byte(flags | recordFlagPayloadCRC)
	if length < 0 {
		length = int64(len(payload))
	}
	be.PutUint64(h[24:], uint64(length))
	be.PutUint32(h[48:], crc32c(payload))
	if !open {
		be.PutUint32(h[52:], crc32c(h[20:52]))
	}
	v.b = append(append(v.b, h...), payload...)
	return v
}

func concat(parts ...[]byte) []byte {
	var out []byte
	for _, p := range parts {
		out = append(out, p...)
	}
	return out
}

func virelCounts(t *testing.T, data []byte) map[string]int64 {
	t.Helper()
	counts, err := NewParser(data).CountEvents(nil)
	if err != nil {
		t.Fatal(err)
	}
	return counts
}

func TestVirelChunkCutBeforeEndOfPartitionKeepsEveryOtherEvent(t *testing.T) {
	for _, name := range []string{"stream", "fin"} {
		t.Run(name, func(t *testing.T) {
			data := readVirelFixture(t, name+".virl")
			want := virelCounts(t, data)
			delete(want, "virel.eos")
			cut := data[:len(data)-3] // without END_OF_PARTITION
			headers, err := NewParser(cut).ChunkHeaders()
			if err != nil {
				t.Fatal(err)
			}
			if len(headers) != 1 || !headers[0].Truncated {
				t.Fatalf("headers %v", headers)
			}
			if got := virelCounts(t, cut); !reflect.DeepEqual(got, want) {
				t.Fatalf("got %v, want %v", got, want)
			}
		})
	}
}

func TestVirelChunkCutInsideAnEventKeepsTheEventsBeforeIt(t *testing.T) {
	for _, name := range []string{"stream", "fin"} {
		t.Run(name, func(t *testing.T) {
			data := readVirelFixture(t, name+".virl")
			full := total(virelCounts(t, data))
			got := total(virelCounts(t, data[:len(data)-10]))
			if got <= full/2 || got >= full {
				t.Fatalf("%d of %d events", got, full)
			}
		})
	}
}

func TestVirelCutStreamingChunkAfterAFinishedChunk(t *testing.T) {
	stream := readVirelFixture(t, "stream.virl")
	fin := readVirelFixture(t, "fin.virl")
	data := concat(fin, stream[:len(stream)/2])
	p := NewParser(data)
	var diags []string
	p.Diagnostics = func(m string) { diags = append(diags, m) }
	headers, err := p.ChunkHeaders()
	if err != nil {
		t.Fatal(err)
	}
	if len(headers) != 2 || headers[0].Truncated || !headers[1].Truncated || headers[1].StreamingComplete {
		t.Fatalf("headers %v", headers)
	}
	if p.UnfinishedChunk() != nil || len(diags) != 1 || !strings.Contains(diags[0], "cut short") {
		t.Fatalf("unfinished %v, diagnostics %q", p.UnfinishedChunk(), diags)
	}
	if got, want := total(virelCounts(t, data)), total(virelCounts(t, fin)); got <= want {
		t.Fatalf("%d events, want more than the %d of the finished chunk", got, want)
	}
}

func TestVirelForeignChunkIsBridged(t *testing.T) {
	for _, tc := range []struct {
		name   string
		mutate func([]byte)
	}{
		{"major 1", func(b []byte) { b[5] = 1 }},
		{"no signature", func(b []byte) { b[66] &^= 0x80 }},
	} {
		t.Run(tc.name, func(t *testing.T) {
			fin := readVirelFixture(t, "fin.virl")
			stream := readVirelFixture(t, "stream.virl")
			foreign := append([]byte(nil), fin...)
			tc.mutate(foreign)
			p := NewParser(concat(fin, foreign, stream))
			var diags []string
			p.Diagnostics = func(m string) { diags = append(diags, m) }
			headers, err := p.ChunkHeaders()
			if err != nil {
				t.Fatal(err)
			}
			if len(headers) != 2 || headers[1].Offset != int64(2*len(fin)) || !headers[1].Streaming {
				t.Fatalf("headers %v", headers)
			}
			if len(diags) != 1 || !strings.Contains(diags[0], "foreign chunk") {
				t.Fatalf("diagnostics %q", diags)
			}
		})
	}
}

func TestVirelForeignChunkAloneIsNotRead(t *testing.T) {
	data := append([]byte(nil), readVirelFixture(t, "fin.virl")...)
	data[5] = 1
	headers, err := NewParser(data).ChunkHeaders()
	if err != nil || len(headers) != 0 {
		t.Fatalf("headers %v, error %v", headers, err)
	}
}

func TestVirelUnknownJfrMajorIsBridged(t *testing.T) {
	foreign := append([]byte(nil), readVirelFixture(t, "ap-cpu.jfr")...)
	foreign[4], foreign[5] = 0, 3
	headers, err := NewParser(concat(foreign, readVirelFixture(t, "fin.virl"))).ChunkHeaders()
	if err != nil || len(headers) != 1 || !headers[0].Native {
		t.Fatalf("headers %v, error %v", headers, err)
	}
}

func TestVirelRecordLengthThatOverflowsIsCutShort(t *testing.T) {
	d := newVirc().stream(1, "format", "jfr").
		record(recordKindData, 1, 0, 0, nil, 0x7FFFFFFFFFFFFFF0, false).b
	c, err := ReadContainer(d)
	if err != nil {
		t.Fatal(err)
	}
	s := c.Stream(1)
	if s.Records() != 1 || s.Bytes() != 0 || s.Complete() || len(s.Extract()) != 0 {
		t.Fatalf("%v", s)
	}
}

func TestVirelHugeSequenceGapIsCountedNotEnumerated(t *testing.T) {
	d := newVirc().stream(1, "format", "jfr").data(1, 0xFFFFFFFF, true, []byte{1, 2, 3, 4}).end().b
	done := make(chan *Stream, 1)
	go func() {
		c, err := ReadContainer(d)
		if err != nil {
			t.Error(err)
			done <- nil
			return
		}
		done <- c.Stream(1)
	}()
	select {
	case s := <-done:
		if s == nil {
			return
		}
		if s.Complete() || s.Missing() != 0xFFFFFFFF || len(s.Gaps()) != MaxListedGaps || s.Gaps()[0] != 0 ||
			!strings.Contains(s.String(), "4294967295 missing") {
			t.Fatalf("%v", s)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("reading the container took more than 10 s")
	}
}

func TestVirelRepeatsAndGapsAreIncomplete(t *testing.T) {
	a := []byte{1}
	repeat := newVirc().stream(1, "format", "jfr").data(1, 0, false, a).data(1, 0, true, a).b
	c, _ := ReadContainer(repeat)
	if c.Stream(1).Complete() {
		t.Fatal("a repeated sequence is complete")
	}
	gap := newVirc().stream(1, "format", "jfr").data(1, 0, false, a).data(1, 2, true, a).b
	c, _ = ReadContainer(gap)
	if s := c.Stream(1); s.Complete() || !reflect.DeepEqual(s.Gaps(), []int64{1}) || s.Missing() != 1 {
		t.Fatalf("%v", s)
	}
}

func TestVirelGzipOutputIsCapped(t *testing.T) {
	var z bytes.Buffer
	w := gzip.NewWriter(&z)
	if _, err := w.Write(make([]byte, 8<<20)); err != nil {
		t.Fatal(err)
	}
	w.Close()
	d := newVirc().stream(1, "format", "jfr", "content-encoding", "gzip").data(1, 0, true, z.Bytes()).end().b
	c, err := ReadContainer(d)
	if err != nil {
		t.Fatal(err)
	}
	s := c.Stream(1)
	if _, err := s.DecodedBytesLimit(1 << 20); err == nil || !strings.Contains(err.Error(), "more than 1048576 bytes") {
		t.Fatalf("error %v", err)
	}
	if b, err := s.DecodedBytes(); err != nil || len(b) != 8<<20 {
		t.Fatalf("%d bytes, error %v", len(b), err)
	}
}

func TestVirelOpenRecordBeforeOtherRecordsIsDamage(t *testing.T) {
	fin := readVirelFixture(t, "fin.virl")
	d := newVirc().stream(1, "format", "virel").
		record(recordKindData, 1, 0, 0, []byte{1, 2, 3}, 3, true).
		stream(2, "format", "virel").data(2, 0, true, fin).end().b
	c, err := ReadContainer(d)
	if err != nil {
		t.Fatal(err)
	}
	if len(c.DamagedSpans) != 1 || !c.Stream(2).Complete() || !c.Clean {
		t.Fatalf("damaged %v, stream 2 %v, clean %t", c.DamagedSpans, c.Stream(2), c.Clean)
	}
	if got, want := virelCounts(t, d), virelCounts(t, fin); !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v, want %v", got, want)
	}
}

func TestVirelTrailingOpenRecordIsValid(t *testing.T) {
	d := newVirc().stream(1, "format", "jfr").record(recordKindData, 1, 0, 0, []byte{1, 2, 3}, 0, true).b
	c, err := ReadContainer(d)
	if err != nil || len(c.DamagedSpans) != 0 || c.Stream(1).Bytes() != 3 {
		t.Fatalf("container %+v, error %v", c, err)
	}
}

func TestVirelUnsupportedEncodingSkipsOnlyThatStream(t *testing.T) {
	fin := readVirelFixture(t, "fin.virl")
	d := newVirc().stream(1, "format", "virel", "content-encoding", "zstd").
		data(1, 0, true, []byte{0x28, 0xb5, 0x2f, 0xfd, 0}).
		stream(2, "format", "virel").data(2, 0, true, fin).end().b
	if got, want := virelCounts(t, d), virelCounts(t, fin); !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v, want %v", got, want)
	}
}

func TestVirelStreamsJoinedForParsingKeepTheirBounds(t *testing.T) {
	stream := readVirelFixture(t, "stream.virl")
	cut := stream[:len(stream)-3] // without END_OF_PARTITION
	fin := readVirelFixture(t, "fin.virl")
	d := newVirc().stream(1, "format", "virel").data(1, 0, true, cut).
		stream(2, "format", "virel").data(2, 0, true, fin).end().b
	want := virelCounts(t, cut)
	for k, v := range virelCounts(t, fin) {
		want[k] += v
	}
	if want["virel.bench.event"] == 0 {
		t.Fatalf("want %v", want)
	}
	if got := virelCounts(t, d); !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v, want %v", got, want)
	}
}

func TestVirelManyStreams(t *testing.T) {
	v := newVirc()
	for i := uint32(1); i <= 20000; i++ {
		v.stream(i, "format", "x-notes").data(i, 0, true, []byte{'n'})
	}
	fin := readVirelFixture(t, "fin.virl")
	v.stream(20001, "format", "virel").data(20001, 0, true, fin).end()
	start := time.Now()
	if got, want := virelCounts(t, v.b), virelCounts(t, fin); !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v, want %v", got, want)
	}
	if d := time.Since(start); d > 30*time.Second {
		t.Fatalf("took %v", d)
	}
}

// An event no larger than its own size field is not an event: the walk stops
// there. Stepping over it would read its type from the next event's bytes.
func TestVirelEventNoLargerThanItsSizeFieldEndsTheWalk(t *testing.T) {
	stream := readVirelFixture(t, "stream.virl")
	bad := concat(stream[:nativeHeaderSize], []byte{1}, stream[nativeHeaderSize:])
	if extent, terminated, _ := walkEvents(bad); extent != nativeHeaderSize || terminated {
		t.Fatalf("walk: extent %d, terminated %t", extent, terminated)
	}
	// The cut chunk has no whole event, so nothing in it is read (Java delivers
	// it empty); the diagnostic says where it ends.
	p := NewParser(bad)
	var diags []string
	p.Diagnostics = func(m string) { diags = append(diags, m) }
	headers, err := p.ChunkHeaders()
	if err != nil || len(headers) != 0 || len(diags) != 1 || !strings.Contains(diags[0], "last whole event at 76") {
		t.Fatalf("headers %v, error %v, diagnostics %q", headers, err, diags)
	}
}

// A type summary count of 2^62 doubled overflows to a negative number: the
// bounds check must still refuse it (spec §4.4).
func TestVirelTypeSummaryCountThatOverflowsWhenDoubledIsRefused(t *testing.T) {
	data := appendVarint([]byte{1}, 1<<62) // summary version 1, count 2^62
	data = append(data, 0)                 // pool count
	err := skipTypeSummary(newReader(data), 0, len(data))
	if err == nil || !strings.Contains(err.Error(), "implausible type summary count") {
		t.Fatalf("error %v", err)
	}
}

// The unfinished chunk ended the whole walk: the streams after its own were
// not read. Same case as the Java VirelContainerRobustnessTest.
func TestVirelUnfinishedChunkEndsOnlyItsOwnStream(t *testing.T) {
	fin := readVirelFixture(t, "fin.virl")
	d := newVirc().stream(1, "format", "jfr").data(1, 0, true, placeholderChunk(32)).
		stream(2, "format", "virel").data(2, 0, true, fin).end().b
	if got, want := virelCounts(t, d), virelCounts(t, fin); !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v, want %v", got, want)
	}
}

func gzipped(t *testing.T, b []byte) []byte {
	t.Helper()
	var z bytes.Buffer
	w := gzip.NewWriter(&z)
	if _, err := w.Write(b); err != nil {
		t.Fatal(err)
	}
	w.Close()
	return z.Bytes()
}

// A limit of math.MaxInt64 overflowed and decoded to nothing, without an error.
func TestVirelDecodedBytesWithoutALimit(t *testing.T) {
	d := newVirc().stream(1, "format", "jfr", "content-encoding", "gzip").
		data(1, 0, true, gzipped(t, []byte("content"))).end().b
	c, err := ReadContainer(d)
	if err != nil {
		t.Fatal(err)
	}
	if b, err := c.Stream(1).DecodedBytesLimit(math.MaxInt64); err != nil || string(b) != "content" {
		t.Fatalf("%q, error %v", b, err)
	}
	if b, err := c.Stream(1).DecodedBytesLimit(-1); err == nil {
		t.Fatalf("%q, want an error", b)
	}
}

// The limit of one stream does not bound a container of many.
func TestVirelGzipStreamsAreCappedTogether(t *testing.T) {
	fin := readVirelFixture(t, "fin.virl")
	z := gzipped(t, fin)
	v := newVirc()
	for i := uint32(1); i <= 4; i++ {
		v.stream(i, "format", "virel", "content-encoding", "gzip").data(i, 0, true, z)
	}
	d := v.end().b
	defer func(old int64) { maxDecodedTotal = old }(maxDecodedTotal)
	maxDecodedTotal = int64(4 * len(fin))
	virelCounts(t, d)
	maxDecodedTotal--
	_, _, err := countAll(t, d)
	if err == nil || !strings.Contains(err.Error(), "bytes together") {
		t.Fatalf("error %v", err)
	}
}

func TestVirelErrorForNothingReadableListsAFewStreams(t *testing.T) {
	v := newVirc()
	for i := uint32(1); i <= 2000; i++ {
		v.stream(i, "format", "x-notes").data(i, 0, false, []byte{1}).data(i, 5000, true, []byte{1})
	}
	_, _, err := countAll(t, v.end().b)
	if err == nil || !strings.Contains(err.Error(), "and 1990 more") || len(err.Error()) > 4000 {
		t.Fatalf("error %v", err)
	}
}
