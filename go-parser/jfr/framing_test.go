package jfr

import (
	"encoding/binary"
	"strconv"
	"strings"
	"testing"
)

// withTail appends tail to a one-chunk recording and adds its length to the
// chunk's size field (header bytes 8-15), so the appended bytes are the last
// "event" of the chunk and everything before them is intact.
func withTail(t *testing.T, tail ...byte) (data []byte, at int) {
	t.Helper()
	rec := cyclicRecording()
	if size := binary.BigEndian.Uint64(rec[8:16]); size != uint64(len(rec)) {
		t.Fatalf("fixture is not one chunk: size field %d, %d bytes", size, len(rec))
	}
	at = len(rec)
	data = append(append([]byte{}, rec...), tail...)
	binary.BigEndian.PutUint64(data[8:16], uint64(len(data)))
	return data, at
}

func countEvents(data []byte) (int, error) {
	n := 0
	// No OnError: these failures must not depend on it.
	err := NewParser(data).Parse(func(*Event) error { n++; return nil })
	return n, err
}

// A chunk whose event framing is broken fails the parse, with or without
// Options.OnError. It used to be reported as a recoverable problem, which
// without OnError (and with one that returns nil) ended the chunk quietly: the
// events read so far were returned as the whole recording. The Java parsers
// fail the same way (BrokenEventFramingTest in parser-core).
func TestBrokenEventFramingFailsTheParse(t *testing.T) {
	intact, err := countEvents(cyclicRecording())
	if err != nil || intact == 0 {
		t.Fatalf("intact fixture: %d events, err %v", intact, err)
	}
	cases := []struct {
		name string
		tail []byte
		want string
	}{
		{"size runs past the chunk", []byte{5}, "has size 5 and runs past the end of the chunk"},
		{"size cut short", []byte{0x80}, "the size of the event at %AT% cannot be read"},
		{"type cut short", []byte{2, 0x80}, "the type of the event at %AT% cannot be read"},
	}
	for _, tc := range cases {
		data, at := withTail(t, tc.tail...)
		want := strings.ReplaceAll(tc.want, "%AT%", strconv.Itoa(at))
		for _, onError := range []func(error) error{nil, func(error) error { return nil }} {
			n := 0
			err := NewParser(data).ParseWith(Options{OnError: onError}, func(*Event) error { n++; return nil })
			if err == nil || !strings.Contains(err.Error(), want) || !strings.Contains(err.Error(), "chunk 1") {
				t.Errorf("%s (OnError set: %v): err = %v after %d events, want one containing %q and the chunk", tc.name, onError != nil, err, n, want)
			}
		}
	}

	// Not every odd tail is damage: a zero size is padding and is read over.
	data, _ := withTail(t, 0, 0)
	if n, err := countEvents(data); err != nil || n != intact {
		t.Errorf("zero padding: %d events, err %v; want %d and no error", n, err, intact)
	}
}
