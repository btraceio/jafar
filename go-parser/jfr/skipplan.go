package jfr

// A skip plan is the inline encoding of a type, compiled once per type into a
// flat list of operations so that skipping a value does not walk the type's
// fields and compare type names for every value. Indexing a checkpoint skips
// every constant pool entry once, so on a recording with millions of pooled
// stack traces this is most of the work of a parse that decodes nothing.
//
// A plan is exactly equivalent to the interpreted skip (skipTypeBody and
// skipField): the same bytes are consumed, and where the interpreted skip
// fails, the plan fails at the same point with the same error. Shapes the plan
// does not cover - a field whose type the metadata does not resolve, an inline
// nesting deeper than maxValueDepth - are not compiled, and those types keep
// the interpreted skip. Java builds the same instructions (TypeSkipper).

type skipOpKind uint8

const (
	// skipVarints skips n varints: a run of varint fields (char, short, int,
	// long, and constant pool references) with nothing else between them.
	skipVarints skipOpKind = iota
	// skipFixed skips the fixed-width fields byte, boolean, float and double;
	// width[i] is the width of the i-th one, n their sum.
	skipFixed
	// skipStr skips one string.
	skipStr
	// skipArray skips an array field: a varint length, then that many
	// values. elem skips one value.
	skipArray
)

type skipOp struct {
	kind skipOpKind
	n    int
	// width lists the widths a skipFixed op merges, so that a failing op can
	// be replayed one field at a time.
	width []int
	// For skipArray: the field, as the interpreted skip names it in its
	// errors, and what one element is.
	field *Field
	elem  *skipElem
	// owner is the depth of the value that holds the array, relative to the
	// type the plan was compiled for.
	owner int
}

// skipElem is one element of an array: a constant pool reference (one varint)
// or an inline value of type ct, skipped with plan.
type skipElem struct {
	pooled bool
	ct     *ClassType
	plan   *skipPlan
}

type skipPlan struct {
	ops []skipOp
	// depth is the deepest inline nesting the plan reaches, relative to the
	// type it was compiled for: the depth the interpreted skip would check
	// against maxValueDepth when skipping a value of that type at depth 0.
	depth int
}

// skipPlanState is what a ClassType holds: not compiled yet, compiled, or not
// compilable (the type keeps the interpreted skip).
type skipPlanState struct {
	plan *skipPlan
	done bool
}

// planFor returns the compiled plan of ct, or nil when ct is skipped by the
// interpreted skip. Plans are compiled on first use and kept on the type,
// which is chunk-scoped and read by one goroutine.
func planFor(ct *ClassType) *skipPlan {
	if ct.skip.done {
		return ct.skip.plan
	}
	b := planBuilder{building: map[*ClassType]bool{}}
	ct.skip = skipPlanState{plan: b.compile(ct), done: true}
	return ct.skip.plan
}

type planBuilder struct {
	// building holds the types whose plans are being compiled, to stop at a
	// type that contains itself through arrays rather than recurse forever.
	building map[*ClassType]bool
}

// compile returns the plan for a value of type ct, or nil when one cannot be
// made.
func (b *planBuilder) compile(ct *ClassType) *skipPlan {
	if b.building[ct] {
		return nil
	}
	b.building[ct] = true
	defer delete(b.building, ct)
	p := &skipPlan{}
	if !b.appendBody(p, ct, 0) {
		return nil
	}
	return p
}

// appendBody appends the operations that skip the inline encoding of a value
// of type ct, which the interpreted skip would reach at depth. It reports
// false when the value cannot be planned.
func (b *planBuilder) appendBody(p *skipPlan, ct *ClassType, depth int) bool {
	if ct == nil || depth > maxValueDepth {
		return false
	}
	if depth > p.depth {
		p.depth = depth
	}
	switch ct.Name {
	case "byte", "boolean":
		p.addFixed(1)
	case "char", "short", "int", "long":
		p.addVarints(1)
	case "float":
		p.addFixed(4)
	case "double":
		p.addFixed(8)
	case "java.lang.String":
		p.ops = append(p.ops, skipOp{kind: skipStr})
	default:
		for _, f := range ct.Fields {
			if !b.appendField(p, f, depth) {
				return false
			}
		}
	}
	return true
}

func (b *planBuilder) appendField(p *skipPlan, f *Field, depth int) bool {
	if f.Dimension == 1 {
		elem := &skipElem{pooled: f.ConstantPool}
		if !f.ConstantPool {
			elem.ct = unwrapSimple(f.Type)
			if elem.ct == nil {
				return false
			}
			elem.plan = b.compile(elem.ct)
			if elem.plan == nil {
				return false
			}
		}
		p.ops = append(p.ops, skipOp{kind: skipArray, field: f, elem: elem, owner: depth})
		return true
	}
	if f.ConstantPool {
		p.addVarints(1)
		return true
	}
	return b.appendBody(p, unwrapSimple(f.Type), depth+1)
}

func (p *skipPlan) addVarints(n int) {
	if k := len(p.ops); k > 0 && p.ops[k-1].kind == skipVarints {
		p.ops[k-1].n += n
		return
	}
	p.ops = append(p.ops, skipOp{kind: skipVarints, n: n})
}

func (p *skipPlan) addFixed(width int) {
	if k := len(p.ops); k > 0 && p.ops[k-1].kind == skipFixed {
		p.ops[k-1].n += width
		p.ops[k-1].width = append(p.ops[k-1].width, width)
		return
	}
	p.ops = append(p.ops, skipOp{kind: skipFixed, n: width, width: []int{width}})
}

// runPlan skips one value as the interpreted skip would at the given depth.
func (c *chunkParser) runPlan(r *reader, p *skipPlan, depth int) error {
	for i := range p.ops {
		op := &p.ops[i]
		switch op.kind {
		case skipVarints:
			r.skipVarints(op.n)
		case skipFixed:
			if r.err == nil && op.n <= len(r.data)-r.pos {
				r.pos += op.n
			} else {
				// Replay field by field, so that a failure names the same
				// field width and offset as the interpreted skip.
				for _, w := range op.width {
					r.skip(w)
				}
			}
		case skipStr:
			if err := skipString(r, c.md.native); err != nil {
				return err
			}
		case skipArray:
			if err := c.runArray(r, op, depth+op.owner); err != nil {
				return err
			}
		}
		if r.err != nil {
			return r.err
		}
	}
	return r.err
}

// runArray skips an array field as skipField does for a field of dimension 1
// owned by a value at the given depth.
func (c *chunkParser) runArray(r *reader, op *skipOp, depth int) error {
	n := r.readVarint()
	if r.err != nil {
		return r.err
	}
	if n < 0 || n > int64(r.remaining()) {
		return fmtArrayLength(op.field, n)
	}
	e := op.elem
	if e.pooled {
		r.skipVarints64(n)
		return r.err
	}
	// The interpreted skip reaches an element's own body at depth+1.
	if depth+1+e.plan.depth > maxValueDepth {
		for i := int64(0); i < n; i++ {
			if err := c.skipTypeBody(r, e.ct, depth+1); err != nil {
				return err
			}
		}
		return nil
	}
	for i := int64(0); i < n; i++ {
		if err := c.runPlan(r, e.plan, depth+1); err != nil {
			return err
		}
	}
	return nil
}
