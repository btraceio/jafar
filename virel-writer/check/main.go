// Command check reads what examples/demo.c writes with Jafar's Go parser and checks every
// value against what the demo wrote: chunk framing and headers, event fields (pooled strings
// with key 0 as null, BYTES, inline strings), forward pool references, pooled stack traces,
// tick conversion, the FINAL-CHUNK flag, and the container stream (its END record naming the
// MANIFEST record before it).
//
// Usage: go run . <dir-written-by-demo>
package main

import (
	"fmt"
	"os"
	"path/filepath"

	"github.com/btraceio/jafar/go-parser/jfr"
)

type chunkSpec struct {
	events     int
	streaming  bool
	startNanos int64
}

var files = []struct {
	name      string
	container bool
	chunks    []chunkSpec
}{
	{"fin.virl", false, []chunkSpec{{50, false, 1700000000000000000}, {30, false, 1700000001000000000}}},
	{"stream.virl", false, []chunkSpec{{40, true, 1700000002000000000}}},
	{"mem.virl", false, []chunkSpec{{20, true, 1700000003000000000}, {10, false, 1700000004000000000}}},
	{"cont.virc", true, []chunkSpec{{15, true, 1700000005000000000}, {5, true, 1700000006000000000}}},
}

func main() {
	if len(os.Args) != 2 {
		fmt.Fprintln(os.Stderr, "usage: check <dir>")
		os.Exit(2)
	}
	failed := false
	for _, f := range files {
		if err := checkFile(filepath.Join(os.Args[1], f.name), f.container, f.chunks); err != nil {
			fmt.Printf("FAIL %s: %v\n", f.name, err)
			failed = true
		} else {
			fmt.Printf("ok   %s\n", f.name)
		}
	}
	if failed {
		os.Exit(1)
	}
}

func checkFile(path string, container bool, want []chunkSpec) error {
	p, err := jfr.Open(path)
	if err != nil {
		return err
	}
	headers, err := p.ChunkHeaders()
	if err != nil {
		return err
	}
	if container {
		c := p.Container()
		if c == nil || !c.Clean || len(c.ChunkStreams()) != 1 || !c.ChunkStreams()[0].Complete() ||
			c.ID != 0xC0FFEE || c.ChunkStreams()[0].Label() != "demo" || len(c.Errors) != 0 {
			return fmt.Errorf("container %+v", c)
		}
	}
	if len(headers) != len(want) {
		return fmt.Errorf("%d chunks, want %d", len(headers), len(want))
	}
	for i, h := range headers {
		w := want[i]
		if !h.Native || h.Streaming != w.streaming || !h.StreamingComplete || h.WriterID != 0x1234 ||
			h.StartNanos != w.startNanos || h.Frequency != 1e9 || h.FileState() != 0 {
			return fmt.Errorf("chunk %d header %v", i+1, h)
		}
		if !w.streaming && h.Duration != 123456 {
			return fmt.Errorf("chunk %d: duration %d not patched", i+1, h.Duration)
		}
		// FINAL-CHUNK (bit 1 at offset 67, spec §3.9.2) only on the last chunk, and only when
		// its header was finalized: a streaming header is never patched.
		if final, wantFinal := h.Features&0x02 != 0, !w.streaming && i == len(headers)-1; final != wantFinal {
			return fmt.Errorf("chunk %d: FINAL-CHUNK %v, want %v", i+1, final, wantFinal)
		}
	}
	chunk, seq, samples := 0, 0, 0
	var problem error
	err = p.ParseWith(jfr.Options{
		OnChunkStart: func(*jfr.ChunkInfo, *jfr.Metadata) error { chunk++; seq = 0; return nil },
	}, func(e *jfr.Event) error {
		if problem != nil {
			return nil
		}
		w := want[chunk-1]
		switch e.Type.Name {
		case "demo.event":
			problem = checkEvent(e, seq, w)
			seq++
		case "demo.sample":
			samples++
			problem = checkSample(e)
		case "virel.eos":
			if seq != w.events {
				problem = fmt.Errorf("chunk %d: %d events, want %d", chunk, seq, w.events)
			}
		default:
			problem = fmt.Errorf("unexpected event type %s", e.Type.Name)
		}
		return nil
	})
	if err != nil {
		return err
	}
	if problem != nil {
		return problem
	}
	if chunk != len(want) || samples != 2*len(want) {
		return fmt.Errorf("%d chunks with %d samples read", chunk, samples)
	}
	return nil
}

func checkEvent(e *jfr.Event, i int, w chunkSpec) error {
	ticks, _ := e.Values["startTime"].(int64)
	label, _ := jfr.Resolve(e.Values["label"]).(string)
	wantLabel := ""
	if i%4 != 0 {
		wantLabel = fmt.Sprintf("label-%d", i%4)
	}
	wantNote := "inline"
	if i%3 == 0 {
		wantNote = "\x01\u00ff" // BYTES read as one char per byte
	}
	switch {
	case ticks != int64(1000+10*i):
		return fmt.Errorf("event %d: startTime %v", i, e.Values["startTime"])
	case e.Values["sequence"] != int64(i):
		return fmt.Errorf("event %d: sequence %v", i, e.Values["sequence"])
	case label != wantLabel:
		return fmt.Errorf("event %d: label %q, want %q", i, label, wantLabel)
	case (i%4 == 0) != (e.Values["label"] == nil):
		return fmt.Errorf("event %d: pool key 0 must read as null, got %v", i, e.Values["label"])
	case e.Values["note"] != wantNote:
		return fmt.Errorf("event %d: note %q, want %q", i, e.Values["note"], wantNote)
	case e.Chunk.AsEpochNanos(ticks) != w.startNanos+ticks:
		return fmt.Errorf("event %d: ticks %d are not chunk-relative: %d", i, ticks, e.Chunk.AsEpochNanos(ticks))
	}
	return nil
}

func checkSample(e *jfr.Event) error {
	st, _ := jfr.ResolveDeep(e.Values["stackTrace"]).(map[string]any)
	frames, _ := st["frames"].([]any) // ResolveDeep turns arrays into slices
	if len(frames) != 2 {
		return fmt.Errorf("sample: stack %v", st)
	}
	var got []string
	for _, fv := range frames {
		f, _ := fv.(map[string]any)
		m, _ := f["method"].(map[string]any)
		got = append(got, fmt.Sprintf("%v@%v", m["name"], f["bci"]))
	}
	if got[0] != "work@13" || got[1] != "main@5" {
		return fmt.Errorf("sample: frames %v", got)
	}
	return nil
}
