package jfr

import (
	"bytes"
	"compress/gzip"
	"encoding/binary"
	"fmt"
	"reflect"
	"strings"
	"testing"
)

// Finding 10 of the #404 review: an incomplete container stream is read as
// the runs of its surviving records (§3.7), and within a run the walk skips
// what is not a readable chunk (§3.9.4). Same cases as the Java parser's
// VirelContainerRobustnessTest.

func sumCounts(a, b map[string]int64) map[string]int64 {
	out := map[string]int64{}
	for k, v := range a {
		out[k] += v
	}
	for k, v := range b {
		out[k] += v
	}
	return out
}

func TestVirelGapBetweenChunksReadsBothSides(t *testing.T) {
	fin, stream := readVirelFixture(t, "fin.virl"), readVirelFixture(t, "stream.virl")
	d := newVirc().stream(1, "format", "virel").data(1, 0, false, fin).data(1, 2, true, stream).end().b
	c, err := ReadContainer(d)
	if err != nil {
		t.Fatal(err)
	}
	if c.Stream(1).Complete() || len(c.Stream(1).Runs()) != 2 {
		t.Fatalf("stream %v, runs %v", c.Stream(1), c.Stream(1).Runs())
	}
	if got, want := virelCounts(t, d), sumCounts(virelCounts(t, fin), virelCounts(t, stream)); !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v, want %v", got, want)
	}
}

func TestVirelGapInsideAChunkResyncsAtTheNextChunk(t *testing.T) {
	multi := readVirelFixture(t, "multi.virl")
	first := int(binary.BigEndian.Uint64(multi[8:]))
	if first <= 3000 || first >= len(multi) {
		t.Fatalf("fixture layout: %d", first)
	}
	d := newVirc().stream(1, "format", "virel").data(1, 0, false, multi[:1000]).data(1, 2, true, multi[2000:]).end().b
	var diags []string
	p := NewParser(d)
	p.Diagnostics = func(s string) { diags = append(diags, s) }
	got, err := p.CountEvents(nil)
	if err != nil {
		t.Fatal(err)
	}
	want := sumCounts(virelCounts(t, multi[:1000]), virelCounts(t, multi[first:]))
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v, want %v", got, want)
	}
	if !strings.Contains(strings.Join(diags, "\n"), "no readable chunk") {
		t.Fatalf("diagnostics %q", diags)
	}
}

func TestVirelJfrChunkWithAGapIsSkipped(t *testing.T) {
	fin, jfr := readVirelFixture(t, "fin.virl"), readVirelFixture(t, "ap-cpu.jfr")
	d := newVirc().stream(1, "format", "virel").data(1, 0, true, fin).
		stream(2, "format", "jfr").data(2, 0, false, jfr[:5000]).data(2, 2, true, jfr[10000:]).end().b
	if got, want := virelCounts(t, d), virelCounts(t, fin); !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v, want %v", got, want)
	}
}

func TestVirelGzipStreamCutShortDecodesItsStart(t *testing.T) {
	fin, stream := readVirelFixture(t, "fin.virl"), readVirelFixture(t, "stream.virl")
	var z bytes.Buffer
	w := gzip.NewWriter(&z)
	w.Write(fin)
	w.Write(stream)
	w.Close()
	gz := z.Bytes()
	d := newVirc().stream(1, "format", "virel", "content-encoding", "gzip").data(1, 0, false, gz[:len(gz)*9/10]).end().b
	c, err := ReadContainer(d)
	if err != nil {
		t.Fatal(err)
	}
	decoded, err := c.Stream(1).Runs()[0].DecodedBytesLimit(1 << 20)
	if err != nil || len(decoded) <= len(fin) || len(decoded) >= len(fin)+len(stream) {
		t.Fatalf("%d bytes decoded, error %v", len(decoded), err)
	}
	if n := virelCounts(t, d)["virel.bench.event"]; n <= 300 {
		t.Fatalf("%d events", n)
	}
}

func TestVirelRunsSplitAtGapsAndBadRecords(t *testing.T) {
	d := newVirc().stream(1, "format", "virel", "content-encoding", "gzip").
		data(1, 0, false, []byte{0}).data(1, 1, false, []byte{1}).data(1, 1, false, []byte{9}).
		data(1, 3, false, []byte{3}).data(1, 4, false, []byte{4}).data(1, 5, true, []byte{5}).end().b
	// each 1-byte record is 57 bytes; before the 64-byte END: sequence 5, then 4
	d[len(d)-64-57-1] ^= 0xFF
	c, err := ReadContainer(d)
	if err != nil {
		t.Fatal(err)
	}
	runs := c.Stream(1).Runs()
	if got := fmt.Sprint(runs); got != "[sequences 0..1 sequences 3..3 sequences 5..5]" {
		t.Fatalf("runs %s", got)
	}
	if !bytes.Equal(runs[0].Extract(), []byte{0, 1}) || !runs[2].EndsStream() {
		t.Fatalf("run 0 %v, run 2 ends %t", runs[0].Extract(), runs[2].EndsStream())
	}
	if _, err := runs[1].DecodedBytesLimit(1 << 20); err == nil || !strings.Contains(err.Error(), "after a gap") {
		t.Fatalf("error %v", err)
	}
}

// A live container's OPEN record holds the rest of multi.virl: both its
// chunks are read, next to the complete fin.virl stream.
func TestVirelLiveContainerReadsItsSurvivingRecords(t *testing.T) {
	got := virelCounts(t, readVirelFixture(t, "live.virc"))
	want := sumCounts(virelCounts(t, readVirelFixture(t, "fin.virl")), virelCounts(t, readVirelFixture(t, "multi.virl")))
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v, want %v", got, want)
	}
}
