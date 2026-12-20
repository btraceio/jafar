#!/usr/bin/env python3
"""Regenerates the VIRC container fixtures in this directory with the VIREL reference container
implementation (validators/virel_container.py of https://github.com/btraceio/virel).

  python3 -I make_fixtures.py /path/to/virel

mixed.virc   - `virel_container.py collect`: fin.virl, ap-cpu.jfr, a private x-notes stream and
               stream.virl, one record each.
split.virc   - multi.virl split one chunk per DATA record, interleaved with ap-cpu.jfr written
               gzip-encoded (content-encoding: gzip) in three records, then a second chunk.
live.virc    - fin.virl complete, then multi.virl's first chunk complete and its second chunk in
               a record left OPEN: the container is live, its second stream incomplete.
empty.virc   - one virel stream ended (STREAM_END) without a chunk, closed with MANIFEST and END:
               a clean, empty recording.

The .virl fixtures themselves come from the reference writer, benchmarks/generation_writer.cpp.
"""
import gzip, os, subprocess, struct, sys, tempfile

here = os.path.dirname(os.path.abspath(__file__))
virel = sys.argv[1]
sys.path.insert(0, os.path.join(virel, "validators"))
import virel_container as vc

def read(name):
    with open(os.path.join(here, name), "rb") as f:
        return f.read()

def chunks(data):
    out, p = [], 0
    while p < len(data):
        n = struct.unpack_from(">Q", data, p + 8)[0]
        out.append(data[p:p + n]); p += n
    return out

tmp = tempfile.mkdtemp()
notes = os.path.join(tmp, "notes.txt")
with open(notes, "wb") as f:
    f.write(b"hello from a private stream\n")
subprocess.check_call([sys.executable, "-B", os.path.join(virel, "validators", "virel_container.py"),
                       "collect", os.path.join(here, "mixed.virc"),
                       "virel:" + os.path.join(here, "fin.virl"),
                       "jfr:" + os.path.join(here, "ap-cpu.jfr"),
                       "x-notes:" + notes,
                       "virel:" + os.path.join(here, "stream.virl")])
os.remove(notes); os.rmdir(tmp)

multi = chunks(read("multi.virl"))
jfr = gzip.compress(read("ap-cpu.jfr"), mtime=0)
with open(os.path.join(here, "split.virc"), "wb") as f:
    w = vc.ContainerWriter(f, container_id=0x5EED)
    a = w.add_stream("virel", [("label", "multi.virl")])
    b = w.add_stream("jfr", [("label", "ap-cpu.jfr.gz"), ("content-encoding", "gzip")])
    w.write(a, multi[0], flags=vc.F_RESYNC)
    third = len(jfr) // 3
    w.write(b, jfr[:third])
    w.write(b, jfr[third:2 * third])
    w.write(a, multi[1], flags=vc.F_RESYNC, end=True)
    w.write(b, jfr[2 * third:], end=True)
    w.close()

with open(os.path.join(here, "live.virc"), "wb") as f:
    w = vc.ContainerWriter(f, container_id=0x11FE)
    a = w.add_stream("virel", [("label", "fin.virl")])
    w.write(a, read("fin.virl"), end=True)
    b = w.add_stream("virel", [("label", "multi.virl")])
    w.write(b, multi[0])
    w.open_record(b)
    w.append(multi[1])
    # left OPEN: no close_record(), no END

with open(os.path.join(here, "empty.virc"), "wb") as f:
    # a clean container whose only stream ended without a chunk: an empty recording
    w = vc.ContainerWriter(f, container_id=0xE0)
    w.add_stream("virel", [("label", "empty")])
    w.close()
