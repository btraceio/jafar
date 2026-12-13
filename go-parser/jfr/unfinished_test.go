package jfr

import (
	"encoding/binary"
	"strings"
	"testing"
)

// A recording whose last chunk is still being written is read up to that
// chunk; an unfinished chunk anywhere else stays an error. The Java parser's
// UnfinishedChunkTest covers the same shapes:
//
//   - async-profiler's placeholder (flightRecorder.cpp writeHeader, v4.1):
//     size 1 GiB, constant pool and metadata offsets 0, duration 0, features 1;
//   - the JVM's chunk before its first metadata: offsets 0, a size that matches
//     the bytes written, a duration, and a non-zero file-state byte.

func unfinishedHeader(length int) []byte {
	chunk := make([]byte, length)
	copy(chunk, "FLR\x00")
	binary.BigEndian.PutUint16(chunk[4:], 2)
	binary.BigEndian.PutUint64(chunk[32:], 1_700_000_000_000_000_000) // start nanos
	binary.BigEndian.PutUint64(chunk[48:], 1)                         // start ticks
	binary.BigEndian.PutUint64(chunk[56:], 1_000_000_000)             // ticks per second
	return chunk
}

func placeholderChunk(payload int) []byte {
	chunk := unfinishedHeader(chunkHeaderSize + payload)
	binary.BigEndian.PutUint64(chunk[8:], 1<<30)
	binary.BigEndian.PutUint32(chunk[64:], 1)
	return chunk
}

func jvmUnfinishedChunk(payload int) []byte {
	chunk := unfinishedHeader(chunkHeaderSize + payload)
	binary.BigEndian.PutUint64(chunk[8:], uint64(len(chunk)))
	binary.BigEndian.PutUint64(chunk[40:], 1_000_000)
	binary.BigEndian.PutUint32(chunk[64:], 0x02000001)
	return chunk
}

func countAll(t *testing.T, data []byte) (int, *Parser, error) {
	t.Helper()
	p := NewParser(data)
	n := 0
	err := p.Parse(func(*Event) error { n++; return nil })
	return n, p, err
}

func joined(parts ...[]byte) []byte {
	var out []byte
	for _, part := range parts {
		out = append(out, part...)
	}
	return out
}

func TestAnUnfinishedLastChunkIsSkipped(t *testing.T) {
	base := nodePoolFixture(t, "intact")
	want, p, err := countAll(t, base)
	if err != nil {
		t.Fatal(err)
	}
	if p.UnfinishedChunk() != nil {
		t.Fatalf("a finished recording reports no unfinished chunk")
	}
	baseChunks, err := NewParser(base).ChunkHeaders()
	if err != nil {
		t.Fatal(err)
	}
	for name, tail := range map[string][]byte{
		"async-profiler placeholder": placeholderChunk(200),
		"placeholder header alone":   placeholderChunk(0),
		"JVM chunk without metadata": jvmUnfinishedChunk(150),
	} {
		data := joined(base, tail)
		got, p, err := countAll(t, data)
		if err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		if got != want {
			t.Errorf("%s: %d events, want the finished chunks' %d", name, got, want)
		}
		u := p.UnfinishedChunk()
		if u == nil || u.Order != len(baseChunks)+1 || u.Offset != int64(len(base)) {
			t.Errorf("%s: unfinished chunk %+v, want order %d at %d", name, u, len(baseChunks)+1, len(base))
		}
		headers, err := NewParser(data).ChunkHeaders()
		if err != nil || len(headers) != len(baseChunks) {
			t.Errorf("%s: ChunkHeaders gave %d header(s), %v; want the %d finished ones", name, len(headers), err, len(baseChunks))
		}
		counts, err := NewParser(data).CountEvents(nil)
		if err != nil {
			t.Errorf("%s: CountEvents: %v", name, err)
		}
		var total int64
		for _, c := range counts {
			total += c
		}
		if total != int64(want) {
			t.Errorf("%s: CountEvents total %d, want %d", name, total, want)
		}
	}
}

func TestAnUnfinishedChunkWithAChunkAfterItIsAnError(t *testing.T) {
	base := nodePoolFixture(t, "intact")
	_, _, err := countAll(t, joined(base, jvmUnfinishedChunk(150), base))
	if err == nil || !strings.Contains(err.Error(), "metadata offset 0 is outside the chunk") {
		t.Fatalf("got %v, want the missing metadata offset rejected", err)
	}
}

func TestAFinishedChunkCutOffIsStillAnError(t *testing.T) {
	base := nodePoolFixture(t, "intact")
	if binary.BigEndian.Uint64(base[40:]) == 0 {
		t.Fatal("the fixture's first chunk must be finished")
	}
	_, _, err := countAll(t, joined(base, base[:len(base)-10]))
	if err == nil || !strings.Contains(err.Error(), "byte(s) are left") {
		t.Fatalf("got %v, want the truncation rejected", err)
	}
}
