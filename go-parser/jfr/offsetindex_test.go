package jfr

import (
	"math/rand"
	"testing"
)

// The offset index answers as a map would, whatever mix of small and large
// indexes it holds and in whatever order they come.
func TestOffsetIndexAnswersAsAMap(t *testing.T) {
	rnd := rand.New(rand.NewSource(1))
	for trial := 0; trial < 300; trial++ {
		hint := rnd.Intn(50)
		x := newOffsetIndex(hint)
		model := map[int64]int{}
		for op := 0; op < 2000; op++ {
			var id int64
			switch rnd.Intn(4) {
			case 0:
				id = int64(rnd.Intn(64))
			case 1:
				id = int64(rnd.Intn(5000))
			case 2:
				id = rnd.Int63()
			default:
				id = -int64(rnd.Intn(10)) - 1
			}
			if rnd.Intn(10) == 0 {
				x.remove(id)
				delete(model, id)
				continue
			}
			off := rnd.Intn(1 << 20)
			_, had := model[id]
			if added := x.add(id, off); added == had {
				t.Fatalf("trial %d: add(%d) reported %v with the entry already present: %v", trial, id, added, had)
			}
			if !had {
				model[id] = off
			}
		}
		for id, want := range model {
			if got, ok := x.get(id); !ok || got != want {
				t.Fatalf("trial %d: get(%d) = %d, %v; want %d", trial, id, got, ok, want)
			}
		}
		for i := 0; i < 2000; i++ {
			id := int64(rnd.Intn(10000)) - 10
			_, want := model[id]
			if _, ok := x.get(id); ok != want {
				t.Fatalf("trial %d: get(%d) found %v, want %v", trial, id, ok, want)
			}
		}
		if x.n != len(model) {
			t.Fatalf("trial %d: %d entries counted, %d held", trial, x.n, len(model))
		}
	}
}

// An offset that does not fit the dense slots is kept in the map.
func TestOffsetIndexKeepsLargeOffsets(t *testing.T) {
	x := newOffsetIndex(4)
	big := 1<<31 + 5
	x.add(1, big)
	x.add(2, 7)
	if got, ok := x.get(1); !ok || got != big {
		t.Fatalf("get(1) = %d, %v", got, ok)
	}
	if got, ok := x.get(2); !ok || got != 7 {
		t.Fatalf("get(2) = %d, %v", got, ok)
	}
}
