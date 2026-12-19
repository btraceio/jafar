package jfr

import (
	"bytes"
	"encoding/binary"
	"fmt"
	"math"
	"os"
	"sort"
	"strings"
	"testing"
)

// The VIREL fixtures are shared with the Java parser's VirelNativeChunkTest,
// VirelChunkFramingTest and VirelContainerTest: the .virl files were written by
// the VIREL reference writer (benchmarks/generation_writer.cpp in
// https://github.com/btraceio/virel) and each .expected file is what the
// reference reader (validators/tcf_reader.py) decodes from it.
const virelFixtures = "../../parser-core/src/test/resources/virel/"

func readVirelFixture(t *testing.T, name string) []byte {
	t.Helper()
	data, err := os.ReadFile(virelFixtures + name)
	if err != nil {
		t.Fatal(err)
	}
	return data
}

// virelLines formats every event with a payload as the Java test does: type
// name, raw start ticks, then the fields in declaration order.
func virelLines(t *testing.T, p *Parser) ([]string, map[string]int) {
	t.Helper()
	var lines []string
	counts := map[string]int{}
	err := p.Parse(func(e *Event) error {
		counts[e.Type.Name]++
		if len(e.Values) == 0 {
			return nil // END_OF_PARTITION carries no payload
		}
		var b strings.Builder
		fmt.Fprintf(&b, "%s\t%v\t", e.Type.Name, e.Values["startTime"])
		first := true
		for _, f := range e.Type.Fields {
			if f.Name == "startTime" {
				continue
			}
			if !first {
				b.WriteByte(' ')
			}
			first = false
			fmt.Fprintf(&b, "%s=%s", f.Name, virelFormat(f.Name, e.Values[f.Name]))
		}
		lines = append(lines, b.String())
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	sort.Strings(lines)
	return lines, counts
}

func virelFormat(field string, raw any) string {
	v := Resolve(raw)
	if field == "stackTrace" {
		st, ok := v.(map[string]any)
		if !ok {
			return fmt.Sprint(v)
		}
		frames, _ := Resolve(st["frames"]).(*Array)
		var b strings.Builder
		b.WriteByte('[')
		for i := 0; frames != nil && i < frames.Len(); i++ {
			frame := Resolve(frames.At(i)).(map[string]any)
			method := Resolve(frame["method"]).(map[string]any)
			if i > 0 {
				b.WriteByte(',')
			}
			fmt.Fprintf(&b, "%v@%v", Resolve(method["name"]), frame["bci"])
		}
		return b.String() + "]"
	}
	if v == nil {
		return "null"
	}
	return fmt.Sprint(v)
}

func readExpected(t *testing.T, name string) []string {
	t.Helper()
	text := strings.TrimRight(string(readVirelFixture(t, name+".expected")), "\n")
	lines := strings.Split(text, "\n")
	sort.Strings(lines)
	return lines
}

func compareLines(t *testing.T, want, got []string) {
	t.Helper()
	if len(want) != len(got) {
		t.Fatalf("%d events decoded, the reference reader decodes %d", len(got), len(want))
	}
	for i := range want {
		if want[i] != got[i] {
			t.Fatalf("line %d:\n got  %q\n want %q", i, got[i], want[i])
		}
	}
}

func TestVirelNativeChunksDecodeAsTheReferenceReader(t *testing.T) {
	for _, name := range []string{"fin", "stream", "multi", "deferred", "samples"} {
		t.Run(name, func(t *testing.T) {
			got, counts := virelLines(t, NewParser(readVirelFixture(t, name+".virl")))
			compareLines(t, readExpected(t, name), got)
			if counts["virel.eos"] == 0 {
				t.Fatalf("no END_OF_PARTITION (virel.eos) event: %v", counts)
			}
		})
	}
}

func TestVirelNativeTicksAreChunkRelative(t *testing.T) {
	for _, name := range []string{"fin", "stream"} {
		t.Run(name, func(t *testing.T) {
			data := readVirelFixture(t, name+".virl")
			startNanos := int64(binary.BigEndian.Uint64(data[32:]))
			startTicks := int64(binary.BigEndian.Uint64(data[48:]))
			frequency := int64(binary.BigEndian.Uint64(data[56:]))
			if startTicks == 0 {
				t.Fatal("the fixture must have non-zero start ticks to tell the two apart")
			}
			n := 0
			err := NewParser(data).Parse(func(e *Event) error {
				ticks, ok := e.Values["startTime"].(int64)
				if !ok {
					return nil
				}
				n++
				want := startNanos + int64(math.Floor(float64(ticks)*(1e9/float64(frequency))+0.5))
				if got := e.Chunk.AsEpochNanos(ticks); got != want {
					return fmt.Errorf("ticks %d: %d, want %d", ticks, got, want)
				}
				return nil
			})
			if err != nil {
				t.Fatal(err)
			}
			if n == 0 {
				t.Fatal("no events with a start time")
			}
		})
	}
}

func TestVirelChunkFraming(t *testing.T) {
	for _, name := range []string{"fin", "stream", "multi", "deferred", "samples"} {
		t.Run(name, func(t *testing.T) {
			data := readVirelFixture(t, name+".virl")
			headers, err := NewParser(data).ChunkHeaders()
			if err != nil {
				t.Fatal(err)
			}
			var covered int64
			for _, h := range headers {
				if !h.Native || h.HeaderSize() != nativeHeaderSize || !h.StreamingComplete {
					t.Fatalf("chunk %v", h)
				}
				if h.Offset != covered {
					t.Fatalf("chunk %d at %d, want %d", h.Order, h.Offset, covered)
				}
				covered += h.Size
			}
			if covered != int64(len(data)) {
				t.Fatalf("chunks cover %d of %d bytes", covered, len(data))
			}
		})
	}
}

func TestVirelStreamingChunkFollowedByAFinalizedOne(t *testing.T) {
	stream := readVirelFixture(t, "stream.virl")
	fin := readVirelFixture(t, "fin.virl")
	headers, err := NewParser(append(append([]byte(nil), stream...), fin...)).ChunkHeaders()
	if err != nil {
		t.Fatal(err)
	}
	if len(headers) != 2 || !headers[0].Streaming || headers[0].Size != int64(len(stream)) || headers[1].Streaming {
		t.Fatalf("headers %v", headers)
	}
}

func TestVirelUnterminatedStreamingChunkIsAnUnfinishedTail(t *testing.T) {
	stream := readVirelFixture(t, "stream.virl")
	fin := readVirelFixture(t, "fin.virl")
	// fin, then stream cut 100 bytes short of its END_OF_PARTITION event
	data := append(append([]byte(nil), fin...), stream[:len(stream)-100]...)
	p := NewParser(data)
	got, _ := virelLines(t, p)
	compareLines(t, readExpected(t, "fin"), got)
	if u := p.UnfinishedChunk(); u == nil || !u.Streaming || u.StreamingComplete {
		t.Fatalf("unfinished chunk %v", u)
	}
}

func TestVirelForeignNativeChunksAreRefused(t *testing.T) {
	for _, tc := range []struct {
		name   string
		mutate func([]byte)
		want   string
	}{
		{"major 1", func(b []byte) { b[5] = 1 }, "native major 1; only native major 0"},
		{"no signature", func(b []byte) { b[66] &^= 0x80 }, "without the native signature"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			data := append([]byte(nil), readVirelFixture(t, "fin.virl")...)
			tc.mutate(data)
			_, err := NewParser(data).ChunkHeaders()
			if err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("error %v, want %q", err, tc.want)
			}
		})
	}
}

func TestVirelContainerMixed(t *testing.T) {
	data := readVirelFixture(t, "mixed.virc")
	c, err := ReadContainer(data)
	if err != nil {
		t.Fatal(err)
	}
	if !c.Clean || len(c.DamagedSpans) != 0 {
		t.Fatalf("container %+v", c)
	}
	// Each chunk stream holds the bytes of one fixture, byte for byte.
	components := map[string][]byte{}
	for _, name := range []string{"fin.virl", "stream.virl", "ap-cpu.jfr"} {
		components[name] = readVirelFixture(t, name)
	}
	matched := 0
	for _, s := range c.ChunkStreams() {
		if !s.Complete() {
			t.Fatalf("%v", s)
		}
		b, err := s.DecodedBytes()
		if err != nil {
			t.Fatal(err)
		}
		for _, comp := range components {
			if bytes.Equal(b, comp) {
				matched++
			}
		}
	}
	if matched != len(c.ChunkStreams()) || matched == 0 {
		t.Fatalf("%d of %d chunk streams match a fixture", matched, len(c.ChunkStreams()))
	}
	// Parsing the container gives as many events as its chunk streams.
	want := int64(0)
	for _, s := range c.ChunkStreams() {
		b, _ := s.DecodedBytes()
		n, err := NewParser(b).CountEvents(nil)
		if err != nil {
			t.Fatal(err)
		}
		want += total(n)
	}
	p := NewParser(data)
	counts, err := p.CountEvents(nil)
	if err != nil {
		t.Fatal(err)
	}
	if got := total(counts); got != want || want == 0 || p.Container() == nil {
		t.Fatalf("%d events from the container, %d from its streams", got, want)
	}
}

func TestVirelContainerSplitAndLive(t *testing.T) {
	for _, name := range []string{"split.virc", "live.virc"} {
		t.Run(name, func(t *testing.T) {
			c, err := ReadContainer(readVirelFixture(t, name))
			if err != nil {
				t.Fatal(err)
			}
			if len(c.ChunkStreams()) == 0 {
				t.Fatal("no chunk streams")
			}
			if _, err := NewParser(readVirelFixture(t, name)).CountEvents(nil); err != nil {
				t.Fatal(err)
			}
		})
	}
}

func TestVirelContainerDamage(t *testing.T) {
	data := readVirelFixture(t, "mixed.virc")
	t.Run("header CRC", func(t *testing.T) {
		d := append([]byte(nil), data...)
		d[20] ^= 0xFF
		if _, err := ReadContainer(d); err == nil || !strings.Contains(err.Error(), "header CRC mismatch") {
			t.Fatalf("error %v", err)
		}
	})
	t.Run("unknown major", func(t *testing.T) {
		d := append([]byte(nil), data...)
		d[9] = 1
		if _, err := ReadContainer(d); err == nil || !strings.Contains(err.Error(), "major 1 is not supported") {
			t.Fatalf("error %v", err)
		}
	})
	t.Run("damaged record header is skipped", func(t *testing.T) {
		d := append([]byte(nil), data...)
		hs := int(binary.BigEndian.Uint16(d[12:]))
		// the first record after the container header
		next := bytes.Index(d[hs+4:], []byte("VREC")) + hs + 4
		second := bytes.Index(d[next+4:], []byte("VREC")) + next + 4
		d[second+9] ^= 0xFF // its stream id, under the static CRC
		c, err := ReadContainer(d)
		if err != nil {
			t.Fatal(err)
		}
		if len(c.DamagedSpans) != 1 || c.DamagedSpans[0][0] != int64(second) {
			t.Fatalf("damaged spans %v, want one at %d", c.DamagedSpans, second)
		}
	})
}

func TestVirelContainerWithoutChunkStreams(t *testing.T) {
	data := readVirelFixture(t, "mixed.virc")
	c, err := ReadContainer(data)
	if err != nil {
		t.Fatal(err)
	}
	// Truncate before the first chunk stream's last record: no complete chunk
	// stream is left.
	cut := len(data)
	for _, s := range c.ChunkStreams() {
		recs := s.bySequence()
		if at := int(recs[0].offset) + recordHeaderSize; at < cut {
			cut = at
		}
	}
	_, err = NewParser(data[:cut]).CountEvents(nil)
	if err == nil || !strings.Contains(err.Error(), "holds no complete virel or jfr stream") {
		t.Fatalf("error %v", err)
	}
}

func total(counts map[string]int64) int64 {
	var n int64
	for _, c := range counts {
		n += c
	}
	return n
}
