package jfr

import (
	"encoding/binary"
	"strings"
	"testing"
)

// Regression tests for the low findings of the #404 review: the VIREL
// container and native chunk rules in
// https://github.com/btraceio/virel/blob/main/doc/TraceContainerFormat.md.

// A record whose payload CRC is wrong, right after damage, is the record
// recovery re-attaches at; its mismatch is listed once.
func TestVirelCRCMismatchAfterDamageIsListedOnce(t *testing.T) {
	d := newVirc().stream(1, "format", "jfr").raw([]byte("XXXX")).data(1, 0, true, []byte{1, 2, 3}).end().b
	d[len(d)-64-1] ^= 0xFF // the last payload byte of the DATA record, before the 64-byte END
	c, err := ReadContainer(d)
	if err != nil {
		t.Fatal(err)
	}
	if len(c.DamagedSpans) != 1 || len(c.Errors) != 1 || !strings.Contains(c.Errors[0], "payload CRC mismatch") {
		t.Fatalf("damaged %v, errors %q", c.DamagedSpans, c.Errors)
	}
}

// An END record is valid only with stream id 0, a 56-byte header and an
// 8-byte payload (§3.3.1).
func TestVirelEndRecordIsCheckedWhole(t *testing.T) {
	base := func() *vircBuilder { return newVirc().stream(1, "format", "jfr").data(1, 0, true, []byte{1}) }
	for name, d := range map[string][]byte{
		"stream id 1":    base().record(recordKindEnd, 1, 0, 0, make([]byte, 8), -1, false).b,
		"empty payload":  base().record(recordKindEnd, 0, 0, 0, nil, -1, false).b,
		"9-byte payload": base().record(recordKindEnd, 0, 0, 0, make([]byte, 9), -1, false).b,
	} {
		c, err := ReadContainer(d)
		if err != nil {
			t.Fatal(err)
		}
		if c.Clean {
			t.Errorf("%s: read as cleanly closed", name)
		}
	}
	c, err := ReadContainer(base().end().b)
	if err != nil || !c.Clean || len(c.Errors) != 0 {
		t.Fatalf("conforming END: clean %t, errors %q, %v", c.Clean, c.Errors, err)
	}
}

// An END whose manifest offset names no MANIFEST record before it still
// closes the container; the disagreement is listed (§3.5).
func TestVirelEndNamingNoManifestIsListed(t *testing.T) {
	end := make([]byte, 8)
	binary.BigEndian.PutUint64(end, 32)
	c, err := ReadContainer(newVirc().stream(1, "format", "jfr").data(1, 0, true, []byte{1}).
		record(recordKindEnd, 0, 0, 0, end, -1, false).b)
	if err != nil {
		t.Fatal(err)
	}
	if !c.Clean || len(c.Errors) != 1 || !strings.Contains(c.Errors[0], "names a MANIFEST record @32") {
		t.Fatalf("clean %t, errors %q", c.Clean, c.Errors)
	}
}

// A chunk caught mid-finalization has its size written while STREAMING is
// still set and its snapshot offset still 0 (§3.9.6): its last state snapshot
// is found by walking its events, so its pooled values resolve.
func TestVirelMidFinalizationChunkKeepsItsPools(t *testing.T) {
	d := append([]byte(nil), readVirelFixture(t, "samples.virl")...)
	d[67] |= flagStreaming
	binary.BigEndian.PutUint64(d[16:], 0) // constant pool offset not written yet
	got, _ := virelLines(t, NewParser(d))
	compareLines(t, readExpected(t, "samples"), got)
}

// A metadata or constant pool offset inside the 76-byte native header is
// rejected when the header is read, as in the Java parser.
func TestVirelOffsetInsideTheHeaderIsRejected(t *testing.T) {
	for _, at := range []int{16, 24} {
		d := append([]byte(nil), readVirelFixture(t, "fin.virl")...)
		binary.BigEndian.PutUint64(d[at:], 70)
		_, err := readChunkHeader(newReader(d), 0, 0)
		if err == nil || !strings.Contains(err.Error(), "offset 70 is outside the chunk") {
			t.Fatalf("offset @%d: %v", at, err)
		}
	}
}

// In a native chunk, a pool reference that does not resolve is reported once
// per pool, and reads as nil without failing the parse (§3.9.4, §4.4); key 0
// is null and is not reported. A JFR chunk reports nothing.
func TestVirelUnresolvedNativeReferenceIsReported(t *testing.T) {
	for _, native := range []bool{true, false} {
		var reports []string
		c := &chunkParser{
			header:   &ChunkHeader{Order: 3},
			md:       &Metadata{native: native},
			diagnose: func(f string, a ...any) { reports = append(reports, f) },
		}
		c.pools = newConstantPools(c)
		p := c.pools.getOrCreate(42)
		for _, id := range []int64{0, 7, 8} {
			if v, err := p.value(id); v != nil || err != nil {
				t.Fatalf("value(%d) = %v, %v", id, v, err)
			}
		}
		if want := map[bool]int{true: 1, false: 0}[native]; len(reports) != want {
			t.Fatalf("native %t: %d report(s), want %d: %q", native, len(reports), want, reports)
		}
	}
}
