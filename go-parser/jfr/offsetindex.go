package jfr

import "math"

// offsetIndex maps a constant pool entry's index to where the entry starts in
// the chunk. Writers number the entries of a pool from small integers up, so
// most indexes are held in a slice indexed by the entry index; an index too
// large for that to pay off goes to a map. Looking an entry up in the slice is
// one bounds check, against a hash and a probe in a map, and indexing a
// checkpoint looks up every entry it holds.
type offsetIndex struct {
	// dense[i] is the offset of entry i plus one, or 0 when there is none.
	dense []int32
	// sparse holds the entries dense does not.
	sparse map[int64]int
	// n counts the entries held, to bound how far dense may grow.
	n int
	// hint is the entry count the pool declared, to size sparse when an
	// index first needs it.
	hint int
}

// denseSlack is how much larger than the number of entries the dense slice
// may grow: indexes up to twice the entry count plus this are kept densely. A
// JDK recording has pools of a few entries with indexes in the thousands;
// those go to the map.
const denseSlack = 64

func newOffsetIndex(hint int) offsetIndex {
	// Writers number entries from 1, so n entries take n+1 slots.
	return offsetIndex{dense: make([]int32, 0, hint+1), hint: hint}
}

// get returns the offset of entry id.
func (x *offsetIndex) get(id int64) (int, bool) {
	if uint64(id) < uint64(len(x.dense)) {
		if v := x.dense[id]; v != 0 {
			return int(v) - 1, true
		}
	}
	// An index dense covers can still be in sparse: its offset did not fit
	// a dense slot.
	if len(x.sparse) == 0 {
		return 0, false
	}
	off, ok := x.sparse[id]
	return off, ok
}

// add records the offset of entry id unless it already has one, and reports
// whether it did.
func (x *offsetIndex) add(id int64, offset int) bool {
	if _, ok := x.get(id); ok {
		return false
	}
	x.n++
	if offset < math.MaxInt32 && id >= 0 {
		// A slot dense already has is used whatever the bound; dense grows
		// only for an index within it.
		if id < int64(len(x.dense)) {
			x.dense[id] = int32(offset + 1)
			return true
		}
		if id < int64(2*x.n+denseSlack) {
			x.grow(int(id) + 1)
			x.dense[id] = int32(offset + 1)
			return true
		}
	}
	if x.sparse == nil {
		x.sparse = make(map[int64]int, max(0, x.hint-x.n+1))
	}
	x.sparse[id] = offset
	return true
}

// grow makes dense hold at least n slots, extending it to its whole capacity.
// Entries already in sparse stay there: get looks there when a dense slot is
// empty.
func (x *offsetIndex) grow(n int) {
	if n > cap(x.dense) {
		c := 2 * cap(x.dense)
		if c < n {
			c = n
		}
		d := make([]int32, len(x.dense), c)
		copy(d, x.dense)
		x.dense = d
	}
	x.dense = x.dense[:cap(x.dense)]
}

// remove forgets entry id.
func (x *offsetIndex) remove(id int64) {
	if uint64(id) < uint64(len(x.dense)) && x.dense[id] != 0 {
		x.dense[id] = 0
		x.n--
		return
	}
	if _, ok := x.sparse[id]; ok {
		delete(x.sparse, id)
		x.n--
	}
}
