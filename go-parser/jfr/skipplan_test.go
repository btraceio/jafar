package jfr

import (
	"fmt"
	"math/rand"
	"os"
	"path/filepath"
	"testing"
)

// The skip plans (skipplan.go) replace walking a type's fields for every value
// skipped. These tests hold them to that walk, kept here as it was before the
// plans: from the same position in the same bytes, both must stop at the same
// position or fail with the same error.

// referenceSkipTypeBody is the interpreted skip as it was before skip plans.
func (c *chunkParser) referenceSkipTypeBody(r *reader, ct *ClassType, depth int) error {
	if ct == nil {
		return fmt.Errorf("cannot skip a value of an unresolved type")
	}
	if depth > maxValueDepth {
		return fmt.Errorf("type %s: value nesting exceeds %d levels", ct.Name, maxValueDepth)
	}
	switch ct.Name {
	case "byte", "boolean":
		r.skip(1)
	case "char", "short", "int", "long":
		r.readVarintChecked()
	case "float":
		r.skip(4)
	case "double":
		r.skip(8)
	case "java.lang.String":
		return skipString(r, false)
	default:
		for _, f := range ct.Fields {
			if err := c.referenceSkipField(r, f, depth); err != nil {
				return err
			}
		}
	}
	return r.err
}

func (c *chunkParser) referenceSkipField(r *reader, f *Field, depth int) error {
	if f.Dimension != 1 {
		return c.referenceSkipFieldValue(r, f, depth)
	}
	n := r.readVarintChecked()
	if r.err != nil {
		return r.err
	}
	if n < 0 || n > int64(r.remaining()) {
		return fmt.Errorf("field %s: implausible array length %d", f.Name, n)
	}
	for i := int64(0); i < n; i++ {
		if err := c.referenceSkipFieldValue(r, f, depth); err != nil {
			return err
		}
	}
	return nil
}

func (c *chunkParser) referenceSkipFieldValue(r *reader, f *Field, depth int) error {
	if f.ConstantPool {
		r.readVarintChecked()
		return r.err
	}
	t := unwrapSimple(f.Type)
	if t == nil {
		return fmt.Errorf("field %s: field type could not be resolved from the chunk metadata", f.Name)
	}
	return c.referenceSkipTypeBody(r, t, depth+1)
}

// referenceSkipConstant is skipConstant over the reference skip.
func (c *chunkParser) referenceSkipConstant(r *reader, ct *ClassType) error {
	if ct.Name == "java.lang.String" {
		return skipString(r, false)
	}
	if f := simpleTypeField(ct); f != nil {
		return c.referenceSkipTypeBody(r, unwrapSimple(f.Type), 0)
	}
	return c.referenceSkipTypeBody(r, ct, 0)
}

// skipFixtures are the recordings in the repository the Go parser reads,
// plus the downloaded ones when present.
func skipFixtures(t *testing.T) map[string][]byte {
	t.Helper()
	paths := []string{
		"../../jfr-shell-tck/src/main/resources/tck-test.jfr",
		"../../shell-core/src/test/resources/compare/jdk-alloc-sample.jfr",
		"../../pprof-shell/src/test/resources/real/ap-cpu.jfr",
		"../../pprof-shell/src/test/resources/real/ap-alloc.jfr",
		"../../pprof-shell/src/test/resources/real/ap-wall.jfr",
		"../../parser-core/src/test/resources/test-ap.jfr",
		"../../parser-core/src/test/resources/test-jfr.jfr",
		"testdata/start-time-shapes.jfr",
		"testdata/node-pool-intact.jfr",
	}
	out := map[string][]byte{}
	for _, p := range paths {
		data, err := os.ReadFile(p)
		if err != nil {
			continue
		}
		if len(data) > 64<<20 {
			continue
		}
		out[filepath.Base(filepath.Dir(p))+"/"+filepath.Base(p)] = data
	}
	if _, ok := out["resources/tck-test.jfr"]; !ok {
		t.Fatal("tck-test.jfr not found")
	}
	return out
}

// skipSite is a place where the parser skips a value: a constant pool entry
// (pooled) or an event payload.
type skipSite struct {
	offset int
	ct     *ClassType
	pooled bool
}

// chunkSites reads the metadata and checkpoints of every chunk of data and
// returns, per chunk, the chunk parser and the sites of its constant pool
// entries and events.
func chunkSites(t *testing.T, data []byte) ([]*chunkParser, [][]skipSite) {
	t.Helper()
	p := NewParser(data)
	var parsers []*chunkParser
	var sites [][]skipSite
	err := p.forEachChunk(func(h *ChunkHeader, chunk []byte) error {
		opts := Options{}
		c := &chunkParser{header: h, info: newChunkInfo(h), data: chunk, cpReader: newReader(chunk), opts: &opts}
		c.pools = newConstantPools(c)
		if err := c.readChunkMetadata(); err != nil {
			return err
		}
		if err := c.readCheckpoints(); err != nil {
			return err
		}
		var s []skipSite
		for _, pool := range c.pools.pools {
			if pool.class == nil {
				continue
			}
			for id := range pool.offsets.dense {
				if off, ok := pool.offsets.get(int64(id)); ok {
					s = append(s, skipSite{off, pool.class, true})
				}
			}
			for _, off := range pool.offsets.sparse {
				s = append(s, skipSite{off, pool.class, true})
			}
		}
		// Event payloads: after the size and type varints of every event.
		r := newReader(chunk)
		if _, err := readChunkHeader(r, h.Order, h.Offset); err != nil {
			return err
		}
		pos := r.position()
		for pos < len(chunk) {
			r.err = nil
			r.seek(pos)
			size := r.readVarint()
			typeID := r.readVarint()
			if r.err != nil || size <= 0 {
				break
			}
			if ct := c.md.Class(typeID); typeID > 1 && ct != nil {
				s = append(s, skipSite{r.position(), ct, false})
			}
			pos += int(size)
		}
		parsers = append(parsers, c)
		sites = append(sites, s)
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	return parsers, sites
}

// compareSkip skips one site with the plan and with the reference skip over
// data and fails the test when they differ.
func compareSkip(t *testing.T, name string, c *chunkParser, data []byte, s skipSite) bool {
	t.Helper()
	planned, reference := newReader(data), newReader(data)
	planned.seek(s.offset)
	reference.seek(s.offset)
	var errP, errR error
	if s.pooled {
		errP = c.skipConstant(planned, s.ct)
		errR = c.referenceSkipConstant(reference, s.ct)
	} else {
		errP = c.skipTypeBody(planned, s.ct, 0)
		errR = c.referenceSkipTypeBody(reference, s.ct, 0)
	}
	if fmt.Sprint(errP) != fmt.Sprint(errR) || (errR == nil && planned.pos != reference.pos) {
		t.Errorf("%s: %s at %d (pooled=%v): plan stopped at %d with %v, reference at %d with %v",
			name, s.ct.Name, s.offset, s.pooled, planned.pos, errP, reference.pos, errR)
		return false
	}
	return true
}

func TestSkipPlansSkipWhatTheFieldWalkSkips(t *testing.T) {
	for name, data := range skipFixtures(t) {
		parsers, sites := chunkSites(t, data)
		n := 0
		for i, c := range parsers {
			for _, s := range sites[i] {
				if !compareSkip(t, name, c, c.data, s) {
					return
				}
				n++
			}
		}
		if n == 0 {
			t.Errorf("%s: nothing was skipped", name)
		}
		t.Logf("%s: %d values skipped alike", name, n)
	}
}

// Damaged bytes: every site is skipped again over a copy of its chunk with a
// few bytes changed after it, so that lengths, string encodings and array
// sizes come out wrong and run past the end of the data.
func TestSkipPlansFailWhereTheFieldWalkFails(t *testing.T) {
	rnd := rand.New(rand.NewSource(42))
	for name, data := range skipFixtures(t) {
		parsers, sites := chunkSites(t, data)
		compared, failed := 0, 0
		for i, c := range parsers {
			for k, s := range sites[i] {
				if k%7 != 0 {
					continue
				}
				damaged := append([]byte(nil), c.data...)
				for j := 0; j < 3; j++ {
					at := s.offset + rnd.Intn(64)
					if at < len(damaged) {
						damaged[at] = byte(rnd.Intn(256))
					}
				}
				// And sometimes cut the chunk just after the site.
				if rnd.Intn(4) == 0 && s.offset+16 < len(damaged) {
					damaged = damaged[:s.offset+1+rnd.Intn(16)]
				}
				if !compareSkip(t, name, c, damaged, s) {
					return
				}
				compared++
				r := newReader(damaged)
				r.seek(s.offset)
				if c.referenceSkipTypeBody(r, s.ct, 0) != nil {
					failed++
				}
			}
		}
		t.Logf("%s: %d damaged values skipped alike, %d of them failing", name, compared, failed)
	}
}

// A type nested deeper than maxValueDepth, and one that holds an array of
// itself, are skipped by the field walk; values of them still skip alike.
func TestSkipPlansLeaveDeepAndRecursiveTypesToTheFieldWalk(t *testing.T) {
	long := &ClassType{Name: "long", primitive: true}
	// node { long v; node[] children }
	node := &ClassType{Name: "test.Node"}
	node.Fields = []*Field{{Name: "v", Type: long}, {Name: "children", Type: node, Dimension: 1}}
	if planFor(node) != nil {
		t.Fatal("a type holding an array of itself got a plan")
	}
	// A chain of inline types deeper than maxValueDepth.
	leaf := &ClassType{Name: "test.Leaf", Fields: []*Field{{Name: "v", Type: long}}}
	deep := leaf
	for i := 0; i < maxValueDepth+2; i++ {
		deep = &ClassType{Name: fmt.Sprintf("test.Level%d", i), Fields: []*Field{{Name: "next", Type: deep}}}
	}
	if planFor(deep) != nil {
		t.Fatal("a type nested deeper than maxValueDepth got a plan")
	}
	c := &chunkParser{}
	// A node with two children, each with none, then a value of the deep type.
	data := []byte{1, 2, 3, 0, 4, 0, 5}
	for _, ct := range []*ClassType{node, deep, leaf} {
		p, ref := newReader(data), newReader(data)
		errP, errR := c.skipTypeBody(p, ct, 0), c.referenceSkipTypeBody(ref, ct, 0)
		if fmt.Sprint(errP) != fmt.Sprint(errR) || p.pos != ref.pos {
			t.Errorf("%s: plan %d %v, reference %d %v", ct.Name, p.pos, errP, ref.pos, errR)
		}
	}
	// A shallower chain gets a plan; skipped from deep inside a value it
	// still fails where the field walk does.
	shallow := leaf
	for i := 0; i < maxValueDepth-3; i++ {
		shallow = &ClassType{Name: fmt.Sprintf("test.Shallow%d", i), Fields: []*Field{{Name: "next", Type: shallow}}}
	}
	if planFor(shallow) == nil {
		t.Fatal("a chain within maxValueDepth got no plan")
	}
	for _, depth := range []int{0, 1, 2, 3, 4, 5} {
		p, ref := newReader(data), newReader(data)
		errP, errR := c.skipTypeBody(p, shallow, depth), c.referenceSkipTypeBody(ref, shallow, depth)
		if fmt.Sprint(errP) != fmt.Sprint(errR) || p.pos != ref.pos {
			t.Errorf("depth %d: plan %d %v, reference %d %v", depth, p.pos, errP, ref.pos, errR)
		}
	}
}

// An array deep inside nested inline values: its elements are skipped at the
// depth of the value that holds the array, not at the depth of the outermost
// value, so a nesting the field walk refuses is refused here too.
func TestSkipPlansSkipArraysAtTheirOwnersDepth(t *testing.T) {
	long := &ClassType{Name: "long", primitive: true}
	chain := func(prefix string, levels int, bottom *ClassType) *ClassType {
		ct := bottom
		for i := 0; i < levels; i++ {
			ct = &ClassType{Name: fmt.Sprintf("%s%d", prefix, i), Fields: []*Field{{Name: "next", Type: ct}}}
		}
		return ct
	}
	elem := chain("test.Elem", 30, &ClassType{Name: "test.ElemLeaf", Fields: []*Field{{Name: "v", Type: long}}})
	holder := &ClassType{Name: "test.Holder", Fields: []*Field{{Name: "items", Type: elem, Dimension: 1}}}
	c := &chunkParser{}
	data := []byte{1, 5}
	for _, levels := range []int{0, 10, 20, 31, 32, 33, 40} {
		outer := chain("test.Outer", levels, holder)
		p, ref := newReader(data), newReader(data)
		errP, errR := c.skipTypeBody(p, outer, 0), c.referenceSkipTypeBody(ref, outer, 0)
		if fmt.Sprint(errP) != fmt.Sprint(errR) || p.pos != ref.pos {
			t.Errorf("%d levels: plan %d %v, reference %d %v", levels, p.pos, errP, ref.pos, errR)
		}
	}
}

// Runs of fixed-width fields are skipped together; cut short, they fail as
// the field walk does, naming the field that does not fit.
func TestSkipPlansFailOnTheFieldThatDoesNotFit(t *testing.T) {
	b := &ClassType{Name: "byte", primitive: true}
	d := &ClassType{Name: "double", primitive: true}
	l := &ClassType{Name: "long", primitive: true}
	ct := &ClassType{Name: "test.Fixed", Fields: []*Field{{Name: "a", Type: b}, {Name: "b", Type: d}, {Name: "c", Type: l}, {Name: "d", Type: l}}}
	c := &chunkParser{}
	full := []byte{1, 2, 3, 4, 5, 6, 7, 8, 9, 0x81, 0x01, 0x05}
	for n := 0; n <= len(full); n++ {
		data := full[:n]
		p, ref := newReader(data), newReader(data)
		errP, errR := c.skipTypeBody(p, ct, 0), c.referenceSkipTypeBody(ref, ct, 0)
		if fmt.Sprint(errP) != fmt.Sprint(errR) || p.pos != ref.pos {
			t.Errorf("%d byte(s): plan %d %v, reference %d %v", n, p.pos, errP, ref.pos, errR)
		}
	}
}

func TestSkipVarintsIsRepeatedReadVarint(t *testing.T) {
	rnd := rand.New(rand.NewSource(7))
	for trial := 0; trial < 20000; trial++ {
		data := make([]byte, rnd.Intn(40))
		for i := range data {
			// Mostly continuation bytes, so nine-byte varints are common.
			if rnd.Intn(3) == 0 {
				data[i] = byte(rnd.Intn(0x80))
			} else {
				data[i] = 0x80 | byte(rnd.Intn(0x80))
			}
		}
		n := rnd.Intn(8)
		a, b := newReader(data), newReader(data)
		a.skipVarints(n)
		for i := 0; i < n; i++ {
			b.readVarintChecked()
		}
		if a.pos != b.pos || fmt.Sprint(a.err) != fmt.Sprint(b.err) {
			t.Fatalf("% x, %d varints: skipVarints at %d (%v), readVarint at %d (%v)", data, n, a.pos, a.err, b.pos, b.err)
		}
		c, d := newReader(data), newReader(data)
		for i := 0; i < n; i++ {
			if x, y := c.readVarint(), d.readVarintChecked(); x != y {
				t.Fatalf("% x: readVarint %d, checked %d", data, x, y)
			}
		}
		if c.pos != d.pos || fmt.Sprint(c.err) != fmt.Sprint(d.err) {
			t.Fatalf("% x: readVarint at %d (%v), checked at %d (%v)", data, c.pos, c.err, d.pos, d.err)
		}
	}
}
