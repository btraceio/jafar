//! Byte-level checks of what the writer produces, read back with a small decoder written from
//! the spec (VIREL doc/TraceContainerFormat.md §3, §3.9, §4), independent of the writer's code.
//! End-to-end decoding by Jafar's Go and Java readers is in examples/ and the CI workflow.

use std::io::Cursor;
use virel_writer::{
    crc32c, ChunkOptions, ContainerOptions, ContainerSink, Error, FieldDef, IoSink, Mark,
    MemorySink, Sink, StreamSink, Writer, FIELD_ARRAY, FIELD_POOLED, TYPE_END_OF_PARTITION,
};

const LONG: u64 = 100;
const STRING: u64 = 101;
const STACK: u64 = 102;
const EVENT: u64 = 200;
const SAMPLE: u64 = 201;

fn varint(b: &[u8], p: &mut usize) -> u64 {
    let mut v = 0u64;
    for i in 0..9 {
        let x = b[*p];
        *p += 1;
        if i == 8 {
            return v | (x as u64) << 56;
        }
        v |= ((x & 0x7f) as u64) << (7 * i);
        if x < 0x80 {
            return v;
        }
    }
    v
}

fn be64(b: &[u8], at: usize) -> u64 {
    u64::from_be_bytes(b[at..at + 8].try_into().unwrap())
}

#[derive(Debug)]
struct Event {
    offset: usize, // chunk-relative
    size: usize,
    type_id: u64,
    body: Vec<u8>, // after size and type
}

#[derive(Debug)]
struct Chunk {
    header: Vec<u8>,
    extent: usize,
    events: Vec<Event>,
}

impl Chunk {
    fn size(&self) -> u64 {
        be64(&self.header, 8)
    }
    fn cp_offset(&self) -> u64 {
        be64(&self.header, 16)
    }
    fn flags(&self) -> u8 {
        self.header[67]
    }
}

/// Splits a VIRL stream into chunks and events, by the spec's rules.
fn chunks(data: &[u8]) -> Vec<Chunk> {
    let mut out = Vec::new();
    let mut at = 0;
    while at < data.len() {
        let d = &data[at..];
        assert_eq!(&d[..4], b"VIRL", "magic at {at}");
        assert_eq!(u16::from_be_bytes([d[4], d[5]]), 0, "native major");
        assert_ne!(d[66] & 0x80, 0, "native signature");
        let declared = be64(d, 8) as usize;
        let streaming = d[67] & 0x04 != 0 && declared == 0;
        let mut events = Vec::new();
        let mut p = 76;
        loop {
            if !streaming && p >= declared {
                break;
            }
            let start = p;
            let size = varint(d, &mut p) as usize;
            let type_id = varint(d, &mut p);
            assert!(size > 0 && start + size <= d.len(), "event at {start}");
            events.push(Event { offset: start, size, type_id, body: d[p..start + size].to_vec() });
            p = start + size;
            if type_id == TYPE_END_OF_PARTITION {
                break;
            }
        }
        let extent = if streaming { p } else { declared };
        assert_eq!(events.last().unwrap().type_id, TYPE_END_OF_PARTITION, "chunk ends with EOS");
        out.push(Chunk { header: d[..76].to_vec(), extent, events });
        at += extent;
    }
    out
}

fn define<S: Sink>(w: &mut Writer<'_, S>) {
    w.define_class("long", LONG, None, &[]).unwrap();
    w.define_class("virel.String", STRING, None, &[]).unwrap();
    w.define_class(
        "t.Stack",
        STACK,
        None,
        &[FieldDef { name: "frames", class_id: LONG, flags: FIELD_ARRAY }],
    )
    .unwrap();
    let ev = [
        FieldDef { name: "startTime", class_id: LONG, flags: 0 },
        FieldDef { name: "label", class_id: STRING, flags: FIELD_POOLED },
        FieldDef { name: "note", class_id: STRING, flags: 0 },
    ];
    w.define_class("t.event", EVENT, Some("jdk.jfr.Event"), &ev).unwrap();
    let s = [
        FieldDef { name: "startTime", class_id: LONG, flags: 0 },
        FieldDef { name: "stackTrace", class_id: STACK, flags: FIELD_POOLED },
    ];
    w.define_class("t.sample", SAMPLE, Some("jdk.jfr.Event"), &s).unwrap();
    w.define_class("virel.eos", TYPE_END_OF_PARTITION, Some("jdk.jfr.Event"), &[]).unwrap();
}

fn opts(streaming: bool) -> ChunkOptions {
    ChunkOptions {
        start_nanos: 1_700_000_000_000_000_000,
        start_ticks: 42,
        ticks_per_second: 1_000_000_000,
        writer_id: 0xABCD,
        streaming,
    }
}

/// One chunk: a snapshot, `n` events, a second snapshot, a sample.
fn body<S: Sink>(w: &mut Writer<'_, S>, n: i64) {
    w.begin_snapshot(0, false).unwrap();
    w.begin_pool(STRING).unwrap();
    w.pool_entry(1).unwrap();
    w.put_string("one");
    w.end_snapshot().unwrap();
    for i in 0..n {
        w.begin_event(EVENT).unwrap();
        w.put_long(10 * i);
        w.put_string_ref((i % 2) as u64); // 0 = null
        if i % 2 == 0 {
            w.put_bytes(&[0, 0xff]);
        } else {
            w.put_string("hi");
        }
        w.end_event().unwrap();
    }
    w.begin_snapshot(10 * n, true).unwrap();
    w.begin_pool(STACK).unwrap();
    w.pool_entry(9).unwrap();
    w.put_long(2);
    w.put_long(7);
    w.put_long(8);
    w.end_snapshot().unwrap();
    w.begin_event(SAMPLE).unwrap();
    w.put_long(5);
    w.put_ref(9);
    w.end_event().unwrap();
}

fn record(streaming: bool, finalize: bool, n: i64) -> Vec<u8> {
    let mut region = vec![0u8; 1 << 20];
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let len = {
        let mut w = Writer::new(MemorySink::new(&mut region), &mut out, &mut meta).unwrap();
        define(&mut w);
        w.begin_chunk(&opts(streaming)).unwrap();
        body(&mut w, n);
        w.end_chunk(777, finalize, true).unwrap();
        w.sink().len()
    };
    region.truncate(len);
    region
}

#[test]
fn finalized_chunk_has_its_header_patched() {
    let data = record(false, true, 20);
    let c = chunks(&data);
    assert_eq!(c.len(), 1);
    let c = &c[0];
    assert_eq!(c.size() as usize, data.len());
    assert_eq!(c.header[64], 0, "file state: finished");
    assert_eq!(c.flags() & 0x04, 0, "STREAMING cleared");
    assert_ne!(c.flags() & 0x02, 0, "FINAL-CHUNK set");
    assert_eq!(be64(&c.header, 40), 777, "duration");
    assert_eq!(be64(&c.header, 24), 76, "metadata right after the header");
    assert_eq!(be64(&c.header, 68), 0xABCD, "writer id");
    // the header's snapshot offset names the last snapshot
    let last = c.events.iter().rfind(|e| e.type_id == 1).unwrap();
    assert_eq!(c.cp_offset() as usize, last.offset);
}

#[test]
fn streaming_chunk_keeps_size_zero_and_is_framed_by_its_terminator() {
    let data = record(true, false, 20);
    let c = chunks(&data);
    assert_eq!(c.len(), 1);
    assert_eq!(c[0].size(), 0);
    assert_ne!(c[0].flags() & 0x04, 0, "STREAMING set");
    assert_eq!(c[0].extent, data.len());
    let eos = c[0].events.last().unwrap();
    assert_eq!((eos.size, eos.body.len()), (3, 0), "END_OF_PARTITION is 3 bytes, no payload");
}

#[test]
fn streaming_chunk_on_a_patchable_sink_can_be_finalized_on_close() {
    let data = record(true, true, 3);
    let c = chunks(&data);
    assert_eq!(c[0].size() as usize, data.len());
    assert_eq!(c[0].flags() & 0x04, 0);
}

#[test]
fn metadata_event_names_encoding_zero_and_every_class() {
    let data = record(true, false, 1);
    let md = &chunks(&data)[0].events[0];
    assert_eq!((md.offset, md.type_id), (76, 0));
    let b = &md.body;
    let mut p = 0;
    let (_start, _dur, _id) = (varint(b, &mut p), varint(b, &mut p), varint(b, &mut p));
    assert_eq!(varint(b, &mut p), 0, "encoding 0, xml-v2");
    let n = varint(b, &mut p) as usize;
    let mut strings = Vec::new();
    for _ in 0..n {
        assert_eq!(b[p], 3, "string table entries are UTF-8");
        p += 1;
        let len = varint(b, &mut p) as usize;
        strings.push(String::from_utf8(b[p..p + len].to_vec()).unwrap());
        p += len;
    }
    for name in ["virel.String", "t.event", "t.sample", "virel.eos", "constantPool", "dimension"] {
        assert!(strings.iter().any(|s| s == name), "{name} in {strings:?}");
    }
    // root element: name, no attributes, two children (metadata, region)
    assert_eq!(strings[varint(b, &mut p) as usize], "root");
    assert_eq!(varint(b, &mut p), 0);
    assert_eq!(varint(b, &mut p), 2);
    assert_eq!(strings[varint(b, &mut p) as usize], "metadata");
    assert_eq!(varint(b, &mut p), 0);
    assert_eq!(varint(b, &mut p), 6, "six classes");
}

#[test]
fn snapshots_chain_backwards_and_carry_their_flags() {
    let data = record(false, true, 4);
    let c = &chunks(&data)[0];
    let snaps: Vec<&Event> = c.events.iter().filter(|e| e.type_id == 1).collect();
    assert_eq!(snaps.len(), 2);
    let delta = |e: &Event| {
        let mut p = 0;
        varint(&e.body, &mut p);
        varint(&e.body, &mut p);
        let d = varint(&e.body, &mut p) as i64;
        (d, e.body[p])
    };
    let ticks = |e: &Event| varint(&e.body, &mut 0);
    assert_eq!((ticks(snaps[0]), ticks(snaps[1])), (0, 40), "snapshot start ticks as given");
    assert_eq!(delta(snaps[0]), (0, 0), "first snapshot: no previous, not a flush");
    let (d, flags) = delta(snaps[1]);
    assert_eq!(snaps[1].offset as i64 + d, snaps[0].offset as i64);
    assert_eq!(flags, 1, "FLUSH");
}

#[test]
fn event_fields_are_encoded_as_declared() {
    let data = record(true, false, 2);
    let c = &chunks(&data)[0];
    let evs: Vec<&Event> = c.events.iter().filter(|e| e.type_id == EVENT).collect();
    // event 0: startTime 0, label key 0 (tag 2, key 0 = null), note BYTES [0, ff]
    assert_eq!(evs[0].body, vec![0, 2, 0, 6, 2, 0, 0xff]);
    // event 1: startTime 10, label key 1, note "hi" (tag 3)
    assert_eq!(evs[1].body, vec![10, 2, 1, 3, 2, b'h', b'i']);
    // the sample cites stack key 9 as a bare varint (pooled non-string field, spec §4.1)
    let s = c.events.iter().find(|e| e.type_id == SAMPLE).unwrap();
    assert_eq!(s.body, vec![5, 9]);
}

#[test]
fn an_event_too_large_for_the_buffer_is_dropped_and_the_writer_goes_on() {
    let mut region = vec![0u8; 1 << 16];
    let (mut out, mut meta) = ([0u8; 512], [0u8; 4096]);
    let mut w = Writer::new(MemorySink::new(&mut region), &mut out, &mut meta).unwrap();
    define(&mut w);
    w.begin_chunk(&opts(true)).unwrap();
    w.begin_event(EVENT).unwrap();
    w.put_long(1);
    w.put_string_ref(0);
    w.put_string(&"x".repeat(1000));
    assert_eq!(w.end_event(), Err(Error::EventTooLarge));
    w.begin_event(EVENT).unwrap();
    w.put_long(2);
    w.put_string_ref(0);
    w.put_null_string();
    w.end_event().unwrap();
    w.end_chunk(0, false, true).unwrap();
    let len = w.sink().len();
    let c = chunks(&region[..len]);
    let evs: Vec<&Event> = c[0].events.iter().filter(|e| e.type_id == EVENT).collect();
    assert_eq!(evs.len(), 1);
    assert_eq!(evs[0].body, vec![2, 2, 0, 0]);
}

#[test]
fn a_finalized_chunk_needs_a_patchable_sink() {
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let mut w = Writer::new(StreamSink(Vec::new()), &mut out, &mut meta).unwrap();
    define(&mut w);
    assert_eq!(w.begin_chunk(&opts(false)), Err(Error::NotSeekable));
    w.begin_chunk(&opts(true)).unwrap();
    w.end_chunk(0, true, true).unwrap(); // finalize is ignored on a stream
    let data = w.into_sink().0;
    assert_eq!(chunks(&data)[0].size(), 0);
}

#[test]
fn calls_out_of_sequence_are_refused() {
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let mut w = Writer::new(StreamSink(Vec::new()), &mut out, &mut meta).unwrap();
    define(&mut w);
    assert_eq!(w.begin_event(EVENT), Err(Error::State), "event outside a chunk");
    w.begin_chunk(&opts(true)).unwrap();
    assert_eq!(w.begin_chunk(&opts(true)), Err(Error::State), "chunk inside a chunk");
    assert_eq!(
        w.define_class("late", 300, None, &[]),
        Err(Error::State),
        "definition inside a chunk"
    );
    w.begin_event(EVENT).unwrap();
    assert_eq!(w.end_chunk(0, false, true), Err(Error::State), "chunk end inside an event");
    assert_eq!(w.pool_entry(1), Err(Error::State), "pool entry outside a pool");
    w.abort_event();
    w.end_chunk(0, false, true).unwrap();
}

#[test]
fn definitions_that_do_not_fit_are_refused_whole() {
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 256]);
    let mut w = Writer::new(StreamSink(Vec::new()), &mut out, &mut meta).unwrap();
    let long_name = "n".repeat(200);
    assert_eq!(w.define_class(&long_name, 3, None, &[]), Err(Error::MetadataFull));
    assert_eq!(w.class_count(), 0);
    w.define_class("long", LONG, None, &[]).unwrap();
    // the class name fits, a field name does not: nothing of the class is kept
    let f = [FieldDef { name: &long_name, class_id: LONG, flags: 0 }];
    assert_eq!(w.define_class("c", 2, None, &f), Err(Error::MetadataFull));
    assert_eq!(w.class_count(), 1);
    assert!(!w.is_declared(2));
}

#[test]
fn several_chunks_follow_each_other() {
    let mut region = vec![0u8; 1 << 20];
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let mut w = Writer::new(MemorySink::new(&mut region), &mut out, &mut meta).unwrap();
    define(&mut w);
    for streaming in [true, false, true] {
        w.begin_chunk(&opts(streaming)).unwrap();
        body(&mut w, 5);
        w.end_chunk(1, false, false).unwrap();
    }
    let len = w.sink().len();
    let c = chunks(&region[..len]);
    assert_eq!(c.len(), 3);
    assert_eq!(c.iter().map(|c| c.extent).sum::<usize>(), len);
    assert_eq!(c[1].size() as usize, c[1].extent);
}

#[test]
fn io_sink_finalizes_through_seek() {
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let mut cur = Cursor::new(Vec::new());
    cur.get_mut().extend_from_slice(b"prefix");
    cur.set_position(6);
    let mut w = Writer::new(IoSink::new(cur).unwrap(), &mut out, &mut meta).unwrap();
    define(&mut w);
    w.begin_chunk(&opts(false)).unwrap();
    body(&mut w, 3);
    w.end_chunk(5, false, true).unwrap();
    let data = w.into_sink().into_inner().into_inner();
    assert_eq!(&data[..6], b"prefix");
    let c = chunks(&data[6..]);
    assert_eq!(c[0].size() as usize, data.len() - 6);
}

// ---------------------------------------------------------------- containers

struct Record {
    offset: usize,
    kind: u16,
    stream: u32,
    seq: u32,
    flags: u8,
    t0: u64,
    t1: u64,
    payload: Vec<u8>,
}

fn records(data: &[u8]) -> Vec<Record> {
    assert_eq!(&data[..8], b"VIRC\r\n\x1a\n");
    assert_eq!(u32::from_be_bytes(data[28..32].try_into().unwrap()), crc32c(&data[..28]));
    let mut out = Vec::new();
    let mut p = u16::from_be_bytes([data[12], data[13]]) as usize;
    while p < data.len() {
        let h = &data[p..p + 56];
        assert_eq!(&h[..4], b"VREC");
        let u32at = |i: usize| u32::from_be_bytes(h[i..i + 4].try_into().unwrap());
        assert_eq!(u32at(16), crc32c(&h[..16]), "static CRC");
        assert_eq!(h[20], 0, "CLOSED");
        assert_eq!(u32at(52), crc32c(&h[20..52]), "dynamic CRC");
        let len = be64(h, 24) as usize;
        let hs = u16::from_be_bytes([h[6], h[7]]) as usize;
        let payload = data[p + hs..p + hs + len].to_vec();
        assert_ne!(h[21] & 2, 0, "PAYLOAD_CRC");
        assert_eq!(u32at(48), crc32c(&payload), "payload CRC");
        out.push(Record {
            offset: p,
            t0: be64(h, 32),
            t1: be64(h, 40),
            kind: u16::from_be_bytes([h[4], h[5]]),
            stream: u32at(8),
            seq: u32at(12),
            flags: h[21],
            payload,
        });
        p += hs + len;
    }
    out
}

#[test]
fn container_carries_the_chunk_stream_in_crc_checked_records() {
    let bare = record(true, false, 30);
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let o =
        ContainerOptions { container_id: 0x5EED, stream_id: 3, format: "virel", label: Some("t") };
    let sink = ContainerSink::new(StreamSink(Vec::new()), &o).unwrap();
    let mut w = Writer::new(sink, &mut out, &mut meta).unwrap();
    define(&mut w);
    assert_eq!(w.begin_chunk(&opts(false)), Err(Error::NotSeekable), "no finalized chunks");
    w.begin_chunk(&opts(true)).unwrap();
    body(&mut w, 30);
    w.end_chunk(777, false, true).unwrap();
    let mut sink = w.into_sink();
    sink.finish().unwrap();
    let data = sink.into_inner().0;

    let recs = records(&data);
    assert_eq!(recs[0].kind, 1, "STREAM first");
    assert_eq!(recs[0].stream, 3);
    // descriptor: 2 entries, format=virel, label=t
    assert_eq!(recs[0].payload, b"\x02\x06format\x05virel\x05label\x01t".to_vec());
    let data_recs: Vec<&Record> = recs.iter().filter(|r| r.kind == 2).collect();
    for (i, r) in data_recs.iter().enumerate() {
        assert_eq!((r.stream, r.seq), (3, i as u32), "sequences 0..n without gaps");
    }
    let last = data_recs.last().unwrap();
    assert!(last.payload.is_empty() && last.flags & 1 != 0, "STREAM_END on an empty last record");
    // a chunk that fits the output buffer is one DATA record, marked RESYNC (§3.4.3, §3.9),
    // carrying the chunk's start and end time
    assert_eq!(data_recs.len(), 2, "one record for the chunk, one for STREAM_END");
    let chunk = data_recs[0];
    assert_eq!(chunk.flags, 2 | 8, "PAYLOAD_CRC | RESYNC");
    let start = opts(true).start_nanos as u64;
    assert_eq!((chunk.t0, chunk.t1), (start, start + 777));
    assert_eq!((last.t0, last.t1), (0, 0));
    // MANIFEST, then END naming it (§3.3.1, §3.5)
    let n = recs.len();
    assert_eq!((recs[n - 2].kind, recs[n - 1].kind), (3, 4), "MANIFEST, then END");
    assert_eq!(be64(&recs[n - 1].payload, 0), recs[n - 2].offset as u64, "END names the manifest");
    let m = &recs[n - 2].payload;
    let mut p = 0;
    let mut fields = Vec::new();
    while p < m.len() {
        fields.push(varint(m, &mut p));
    }
    let payload: u64 = data_recs.iter().map(|r| r.payload.len() as u64).sum();
    assert_eq!(
        fields,
        vec![1, 1, 3, recs[0].offset as u64, 2, payload, start, start + 777, 1, 0],
        "version, one stream (id, STREAM record, DATA records, bytes, times, ENDED), no index"
    );
    // the stream's bytes are exactly the bare chunk stream
    let stream: Vec<u8> = data_recs.iter().flat_map(|r| r.payload.iter().copied()).collect();
    assert_eq!(stream, bare);
}

// ---------------------------------------------------------------- contract checks

/// Records the bytes as first written (patches not applied) and every patch, in order.
#[derive(Default)]
struct Spy {
    written: Vec<u8>,
    patches: Vec<(u64, Vec<u8>)>,
    marks: usize,
}

impl Sink for Spy {
    fn write(&mut self, bytes: &[u8]) -> virel_writer::Result<()> {
        self.written.extend_from_slice(bytes);
        Ok(())
    }
    fn can_patch(&self) -> bool {
        true
    }
    fn patch(&mut self, offset: u64, bytes: &[u8]) -> virel_writer::Result<()> {
        self.patches.push((offset, bytes.to_vec()));
        Ok(())
    }
    fn mark(&mut self, _: Mark) {
        self.marks += 1;
    }
}

#[test]
fn a_finalized_chunk_is_written_streaming_first_and_clears_streaming_last() {
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let mut w = Writer::new(Spy::default(), &mut out, &mut meta).unwrap();
    define(&mut w);
    w.begin_chunk(&opts(false)).unwrap();
    body(&mut w, 3);
    w.end_chunk(9, false, true).unwrap();
    let spy = w.into_sink();
    // as first written: the streaming state (§3.9.6), readable if the writer dies here
    assert_eq!(be64(&spy.written, 8), 0, "size 0");
    assert_eq!(spy.written[67], 0x01 | 0x04, "STREAMING set");
    assert_eq!(spy.written[64], 0, "file state COMPLETE");
    // the size and the other fields first (STREAMING still set), STREAMING cleared last
    assert_eq!(spy.patches.len(), 2);
    let (at, fields) = &spy.patches[0];
    assert_eq!((*at, fields.len()), (8, 60));
    assert_eq!(be64(fields, 0) as usize, spy.written.len(), "size");
    assert_eq!(fields[67 - 8], 0x01 | 0x02 | 0x04, "FINAL-CHUNK set, STREAMING still set");
    assert_eq!(spy.patches[1], (67, vec![0x01 | 0x02]), "STREAMING cleared last");
    assert_eq!(spy.marks, 2, "chunk start and end marked");
}

#[test]
fn final_chunk_flag_only_when_asked_and_no_chunk_after_it() {
    let mut region = vec![0u8; 1 << 16];
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let mut w = Writer::new(MemorySink::new(&mut region), &mut out, &mut meta).unwrap();
    define(&mut w);
    w.begin_chunk(&opts(false)).unwrap();
    w.end_chunk(1, false, false).unwrap();
    w.begin_chunk(&opts(false)).unwrap();
    w.end_chunk(1, false, true).unwrap();
    assert_eq!(w.begin_chunk(&opts(true)), Err(Error::State), "no chunk after the final one");
    let len = w.sink().len();
    let c = chunks(&region[..len]);
    assert_eq!((c[0].flags() & 0x02, c[1].flags() & 0x02), (0, 0x02));
}

#[test]
fn every_value_kind_is_encoded() {
    let mut region = vec![0u8; 1 << 16];
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let mut w = Writer::new(MemorySink::new(&mut region), &mut out, &mut meta).unwrap();
    for (name, id) in [("byte", 110), ("boolean", 111), ("float", 112), ("double", 113)] {
        w.define_class(name, id, None, &[]).unwrap();
    }
    let f = [
        FieldDef { name: "b", class_id: 110, flags: 0 },
        FieldDef { name: "z", class_id: 111, flags: 0 },
        FieldDef { name: "f", class_id: 112, flags: 0 },
        FieldDef { name: "d", class_id: 113, flags: 0 },
    ];
    w.define_class("t.kinds", 300, Some("jdk.jfr.Event"), &f).unwrap();
    w.begin_chunk(&opts(true)).unwrap();
    w.begin_event(300).unwrap();
    w.put_byte(-2);
    w.put_boolean(true);
    w.put_float(1.5);
    w.put_double(-2.25);
    w.end_event().unwrap();
    w.end_chunk(0, false, true).unwrap();
    let len = w.sink().len();
    let c = chunks(&region[..len]);
    let e = c[0].events.iter().find(|e| e.type_id == 300).unwrap();
    let mut want = vec![0xfe, 1];
    want.extend_from_slice(&1.5f32.to_be_bytes());
    want.extend_from_slice(&(-2.25f64).to_be_bytes());
    assert_eq!(e.body, want, "byte raw, boolean 0/1, float and double big-endian IEEE 754");
}

#[test]
fn end_of_partition_is_declared_when_the_first_chunk_starts() {
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let mut w = Writer::new(StreamSink(Vec::new()), &mut out, &mut meta).unwrap();
    w.define_class("long", LONG, None, &[]).unwrap();
    assert!(!w.is_declared(TYPE_END_OF_PARTITION));
    w.begin_chunk(&opts(true)).unwrap();
    assert!(w.is_declared(TYPE_END_OF_PARTITION));
    assert_eq!(w.class_count(), 2);
    w.end_chunk(0, false, true).unwrap();
    let data = w.into_sink().0;
    let md = &chunks(&data)[0].events[0];
    assert!(md.body.windows(9).any(|x| x == b"virel.eos"), "virel.eos in the metadata");
}

#[test]
fn type_ids_are_declared_once_and_before_use() {
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let mut w = Writer::new(StreamSink(Vec::new()), &mut out, &mut meta).unwrap();
    w.define_class("long", LONG, None, &[]).unwrap();
    assert_eq!(w.define_class("other", LONG, None, &[]), Err(Error::Invalid), "duplicate id");
    assert_eq!(w.class_count(), 1);
    let f = [FieldDef { name: "s", class_id: STRING, flags: 0 }];
    w.define_class("t.event", EVENT, Some("jdk.jfr.Event"), &f).unwrap();
    assert_eq!(w.begin_chunk(&opts(true)), Err(Error::Invalid), "field of an undeclared type");
    w.define_class("virel.String", STRING, None, &[]).unwrap();
    w.begin_chunk(&opts(true)).unwrap();
    assert_eq!(w.begin_event(SAMPLE), Err(Error::Invalid), "undeclared event type");
    w.begin_snapshot(0, false).unwrap();
    assert_eq!(w.begin_pool(STACK), Err(Error::Invalid), "undeclared pool type");
    assert_eq!(w.end_snapshot(), Err(Error::Invalid), "the snapshot is dropped");
    w.begin_event(EVENT).unwrap();
    w.put_string("ok");
    w.end_event().unwrap();
    w.end_chunk(0, false, true).unwrap();
    let data = w.into_sink().0;
    let c = &chunks(&data)[0];
    assert_eq!(c.events.iter().filter(|e| e.type_id == 1).count(), 0, "no snapshot written");
    assert_eq!(c.events.iter().filter(|e| e.type_id == EVENT).count(), 1);
}

#[test]
fn values_outside_an_event_or_entry_are_ignored_and_reported() {
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let mut w = Writer::new(StreamSink(Vec::new()), &mut out, &mut meta).unwrap();
    define(&mut w);
    w.begin_chunk(&opts(true)).unwrap();
    w.put_long(1); // outside any event
    assert_eq!(w.begin_event(EVENT), Err(Error::State), "reported by the next call");
    w.begin_snapshot(0, false).unwrap();
    w.begin_pool(STRING).unwrap();
    w.put_string("before any entry");
    w.pool_entry(1).unwrap();
    w.put_string("one");
    w.end_snapshot().unwrap();
    assert_eq!(w.flush(), Err(Error::State), "reported once");
    w.flush().unwrap();
    w.end_chunk(0, false, true).unwrap();
    let data = w.into_sink().0;
    let c = &chunks(&data)[0];
    let snap = c.events.iter().find(|e| e.type_id == 1).unwrap();
    assert!(!snap.body.windows(6).any(|x| x == b"before"), "the stray value was not written");
}

/// Counts bytes, keeps none.
struct Discard(u64);

impl Sink for Discard {
    fn write(&mut self, b: &[u8]) -> virel_writer::Result<()> {
        self.0 += b.len() as u64;
        Ok(())
    }
    fn can_patch(&self) -> bool {
        false
    }
    fn patch(&mut self, _: u64, _: &[u8]) -> virel_writer::Result<()> {
        Err(Error::NotSeekable)
    }
}

#[test]
fn an_event_past_the_size_limit_is_dropped() {
    let mut out = vec![0u8; (1 << 28) + 4096];
    let mut meta = [0u8; 4096];
    let mut w = Writer::new(Discard(0), &mut out, &mut meta).unwrap();
    define(&mut w);
    w.begin_chunk(&opts(true)).unwrap();
    w.flush().unwrap();
    let before = w.sink().0;
    let big = vec![b'x'; 1 << 28];
    w.begin_event(EVENT).unwrap();
    w.put_long(1);
    w.put_string_ref(0);
    w.put_string_bytes(&big);
    assert_eq!(w.end_event(), Err(Error::Invalid), "an event of 2^28 bytes or more");
    w.flush().unwrap();
    assert_eq!(w.sink().0, before, "nothing of it written");
    w.end_chunk(0, false, true).unwrap();
    assert_eq!(w.sink().0, before + 3, "only END_OF_PARTITION after it");
}

#[test]
fn a_full_memory_region_fails_with_io_and_bad_ticks_are_invalid() {
    let mut region = [0u8; 64]; // smaller than a chunk header
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let mut w = Writer::new(MemorySink::new(&mut region), &mut out, &mut meta).unwrap();
    define(&mut w);
    let mut o = opts(true);
    o.ticks_per_second = 0;
    assert_eq!(w.begin_chunk(&o), Err(Error::Invalid));
    w.begin_chunk(&opts(true)).unwrap();
    assert_eq!(w.end_chunk(0, false, true), Err(Error::Io));
}

#[test]
fn close_ends_an_open_chunk_and_is_final() {
    let mut region = vec![0u8; 1 << 16];
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let mut w = Writer::new(MemorySink::new(&mut region), &mut out, &mut meta).unwrap();
    define(&mut w);
    w.begin_chunk(&opts(true)).unwrap();
    w.begin_event(EVENT).unwrap();
    w.put_long(1); // an unfinished event: dropped
    w.close().unwrap();
    w.close().unwrap();
    assert_eq!(w.begin_chunk(&opts(true)), Err(Error::State));
    assert_eq!(w.define_class("late", 400, None, &[]), Err(Error::State));
    let len = w.sink().len();
    let c = chunks(&region[..len]);
    assert_eq!(c.len(), 1);
    assert_eq!(c[0].size() as usize, len, "finalized on close (patchable sink)");
    assert_eq!(c[0].flags() & 0x06, 0x02, "FINAL-CHUNK set, STREAMING cleared");
    assert!(c[0].events.iter().all(|e| e.type_id != EVENT), "the unfinished event dropped");
}

#[test]
fn finishing_a_container_twice_writes_it_once() {
    let o = ContainerOptions { container_id: 1, stream_id: 1, format: "virel", label: None };
    let mut sink = ContainerSink::new(StreamSink(Vec::new()), &o).unwrap();
    sink.finish().unwrap();
    let once = sink.inner().0.len();
    sink.finish().unwrap();
    assert_eq!(sink.inner().0.len(), once);
    assert_eq!(sink.write(b"late"), Err(Error::State));
    let recs = records(&sink.into_inner().0);
    assert_eq!(recs.iter().map(|r| r.kind).collect::<Vec<_>>(), vec![1, 2, 3, 4]);
}

/// A patchable in-memory sink whose next writes or patches can be made to fail: `fail_write`
/// set to n fails the n-th write from now (a write of parts counts once and is all or nothing).
struct Flaky {
    data: Vec<u8>,
    fail_write: std::rc::Rc<std::cell::Cell<u32>>,
    fail_patch: std::rc::Rc<std::cell::Cell<u32>>,
}

fn due(c: &std::cell::Cell<u32>) -> bool {
    match c.get() {
        0 => false,
        n => {
            c.set(n - 1);
            n == 1
        }
    }
}

impl Flaky {
    fn new() -> Self {
        Flaky { data: Vec::new(), fail_write: Default::default(), fail_patch: Default::default() }
    }
}

impl Sink for Flaky {
    fn write(&mut self, bytes: &[u8]) -> virel_writer::Result<()> {
        self.write_parts(&[bytes])
    }
    fn write_parts(&mut self, parts: &[&[u8]]) -> virel_writer::Result<()> {
        if due(&self.fail_write) {
            return Err(Error::Io);
        }
        for p in parts {
            self.data.extend_from_slice(p);
        }
        Ok(())
    }
    fn can_patch(&self) -> bool {
        true
    }
    fn patch(&mut self, offset: u64, bytes: &[u8]) -> virel_writer::Result<()> {
        if due(&self.fail_patch) {
            return Err(Error::Io);
        }
        let o = offset as usize;
        self.data[o..o + bytes.len()].copy_from_slice(bytes);
        Ok(())
    }
}

#[test]
fn bootstrap_reserved_and_end_of_partition_ids_are_refused() {
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let mut w = Writer::new(Flaky::new(), &mut out, &mut meta).unwrap();
    for id in [0, 1, 1 << 62, u64::MAX] {
        assert_eq!(w.define_class("x", id, None, &[]), Err(Error::Invalid), "id {id}");
    }
    let f = [FieldDef { name: "v", class_id: LONG, flags: 0 }];
    assert_eq!(w.define_class("virel.eos", TYPE_END_OF_PARTITION, None, &f), Err(Error::Invalid));
    assert_eq!(w.define_class("my.eight", TYPE_END_OF_PARTITION, None, &[]), Err(Error::Invalid));
    define(&mut w); // declares virel.eos itself
    w.define_class("dyn", (1 << 62) - 1, None, &[]).unwrap();
    w.begin_chunk(&opts(true)).unwrap();
    assert_eq!(w.begin_event(TYPE_END_OF_PARTITION), Err(Error::Invalid));
    w.end_chunk(0, true, true).unwrap();
    let c = chunks(&w.sink().data);
    assert_eq!(c[0].events.iter().filter(|e| e.type_id == TYPE_END_OF_PARTITION).count(), 1);
}

#[test]
fn end_chunk_after_a_failed_write_takes_no_records_and_retries_once() {
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let sink = Flaky::new();
    let fail = sink.fail_write.clone();
    let mut w = Writer::new(sink, &mut out, &mut meta).unwrap();
    define(&mut w);
    w.begin_chunk(&opts(false)).unwrap();
    body(&mut w, 3);
    fail.set(1);
    assert_eq!(w.end_chunk(5, true, true), Err(Error::Io));
    assert_eq!(w.begin_event(EVENT), Err(Error::State), "no event after END_OF_PARTITION");
    assert_eq!(w.begin_snapshot(0, false), Err(Error::State), "no snapshot after it either");
    w.end_chunk(5, true, true).unwrap();
    let data = &w.sink().data;
    let c = chunks(data);
    assert_eq!(c.len(), 1);
    assert_eq!(c[0].size() as usize, data.len());
    assert_eq!(c[0].flags() & 0x06, 0x02, "FINAL-CHUNK set, STREAMING cleared");
    let eos = c[0].events.iter().filter(|e| e.type_id == TYPE_END_OF_PARTITION).count();
    assert_eq!(eos, 1, "END_OF_PARTITION written once");
}

#[test]
fn end_chunk_after_a_failed_patch_retries_the_patch() {
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let sink = Flaky::new();
    let fail = sink.fail_patch.clone();
    let mut w = Writer::new(sink, &mut out, &mut meta).unwrap();
    define(&mut w);
    w.begin_chunk(&opts(false)).unwrap();
    body(&mut w, 3);
    for n in [1, 2] {
        // the first patch (size, FINAL) or the second (STREAMING cleared) fails
        fail.set(n);
        assert_eq!(w.end_chunk(5, true, true), Err(Error::Io), "patch {n}");
    }
    w.end_chunk(5, true, true).unwrap();
    assert!(!w.in_chunk());
    let data = &w.sink().data;
    let c = chunks(data);
    assert_eq!(c[0].size() as usize, data.len());
    assert_eq!(be64(&c[0].header, 40), 5, "duration");
    assert_eq!(c[0].flags() & 0x06, 0x02, "FINAL-CHUNK set, STREAMING cleared");
}

#[test]
fn close_marks_the_last_finalized_chunk_final() {
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let mut w = Writer::new(Flaky::new(), &mut out, &mut meta).unwrap();
    define(&mut w);
    for _ in 0..2 {
        w.begin_chunk(&opts(false)).unwrap();
        body(&mut w, 2);
        w.end_chunk(5, true, false).unwrap();
    }
    w.close().unwrap();
    let c = chunks(&w.sink().data);
    assert_eq!(c.len(), 2);
    assert_eq!(c[0].flags() & 0x06, 0, "an earlier chunk is not final");
    assert_eq!(c[1].flags() & 0x06, 0x02, "the last chunk is FINAL-CHUNK on close");
}

#[test]
fn a_failed_close_can_be_retried() {
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let sink = Flaky::new();
    let fail = sink.fail_write.clone();
    let mut w = Writer::new(sink, &mut out, &mut meta).unwrap();
    define(&mut w);
    w.begin_chunk(&opts(true)).unwrap();
    body(&mut w, 2);
    fail.set(1);
    assert_eq!(w.close(), Err(Error::Io));
    assert_eq!(w.begin_event(EVENT), Err(Error::State), "closing: no more events");
    w.close().unwrap();
    let data = &w.sink().data;
    let c = chunks(data);
    assert_eq!(c.len(), 1);
    assert_eq!(c[0].size() as usize, data.len());
    assert_eq!(c[0].flags() & 0x06, 0x02, "ended as the final chunk");
}

#[test]
fn a_chunk_record_retried_after_a_failed_write_keeps_resync() {
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let o = ContainerOptions { container_id: 1, stream_id: 1, format: "virel", label: None };
    let inner = Flaky::new();
    let fail = inner.fail_write.clone();
    let mut w = Writer::new(ContainerSink::new(inner, &o).unwrap(), &mut out, &mut meta).unwrap();
    define(&mut w);
    for i in 0..2 {
        w.begin_chunk(&opts(true)).unwrap();
        body(&mut w, 2);
        if i == 1 {
            fail.set(1);
            assert_eq!(w.end_chunk(5, false, true), Err(Error::Io));
        }
        w.end_chunk(5, false, i == 1).unwrap();
    }
    w.sink_mut().finish().unwrap();
    let recs = records(&w.into_sink().into_inner().data);
    let starts: Vec<u8> =
        recs.iter().filter(|r| r.payload.starts_with(b"VIRL")).map(|r| r.flags).collect();
    assert_eq!(starts.len(), 2);
    assert!(starts.iter().all(|f| f & 0x08 != 0), "RESYNC on every chunk start: {starts:x?}");
}

#[test]
fn finishing_a_container_after_a_failed_manifest_write_completes_it() {
    let o = ContainerOptions { container_id: 1, stream_id: 1, format: "virel", label: None };
    let inner = Flaky::new();
    let fail = inner.fail_write.clone();
    let mut sink = ContainerSink::new(inner, &o).unwrap();
    fail.set(2); // the STREAM_END record goes through, MANIFEST and END fail
    assert_eq!(sink.finish(), Err(Error::Io));
    sink.finish().unwrap();
    let recs = records(&sink.into_inner().data);
    assert_eq!(recs.iter().map(|r| r.kind).collect::<Vec<_>>(), vec![1, 2, 3, 4]);
}

/// A sink that takes part of a write before it fails, as a file on a full disk does: `fail_write`
/// set to n fails the n-th write from now after half its bytes. Seekable or not.
struct Short {
    data: std::io::Cursor<Vec<u8>>,
    fail_write: std::rc::Rc<std::cell::Cell<u32>>,
}

impl std::io::Write for Short {
    fn write(&mut self, b: &[u8]) -> std::io::Result<usize> {
        match self.fail_write.get() {
            2 => {
                self.fail_write.set(1);
                self.data.write(&b[..b.len() / 2])
            }
            1 => {
                self.fail_write.set(0);
                Err(std::io::ErrorKind::StorageFull.into())
            }
            _ => self.data.write(b),
        }
    }
    fn flush(&mut self) -> std::io::Result<()> {
        Ok(())
    }
}

impl std::io::Seek for Short {
    fn seek(&mut self, p: std::io::SeekFrom) -> std::io::Result<u64> {
        self.data.seek(p)
    }
}

/// Writes 20 events; the write in `end_chunk` fails after half its bytes, then works again.
fn short_write<S: Sink>(sink: S, fail: &std::cell::Cell<u32>, streaming: bool) -> (Vec<Error>, S)
where
    S: Sink,
{
    let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
    let mut errors = Vec::new();
    let mut w = Writer::new(sink, &mut out, &mut meta).unwrap();
    define(&mut w);
    w.begin_chunk(&opts(streaming)).unwrap();
    body(&mut w, 20);
    fail.set(2);
    for _ in 0..2 {
        errors.extend(w.end_chunk(5, true, true).err());
    }
    errors.extend(w.close().err());
    (errors, w.into_sink())
}

#[test]
fn a_short_write_to_a_seekable_sink_is_overwritten_by_the_retry() {
    let fail = std::rc::Rc::new(std::cell::Cell::new(0));
    let short = Short { data: Default::default(), fail_write: fail.clone() };
    let (errors, sink) = short_write(IoSink::new(short).unwrap(), &fail, false);
    assert_eq!(errors, [Error::Io], "the retry and close succeed");
    let data = sink.into_inner().data.into_inner();
    let c = chunks(&data);
    assert_eq!(c.len(), 1);
    assert_eq!(c[0].size() as usize, data.len());
    assert_eq!(c[0].events.iter().filter(|e| e.type_id == EVENT).count(), 20);
}

#[test]
fn a_short_write_to_a_stream_ends_the_writing() {
    let fail = std::rc::Rc::new(std::cell::Cell::new(0));
    let short = Short { data: Default::default(), fail_write: fail.clone() };
    let (errors, sink) = short_write(StreamSink(short), &fail, true);
    // writing on would put the same events after the half that was taken
    assert_eq!(errors, [Error::Torn, Error::Torn, Error::Torn]);
    let whole = record(true, false, 20);
    let data = sink.0.data.into_inner();
    assert!(!data.is_empty() && data.len() < whole.len());
    assert_eq!(data[..], whole[..data.len()], "a prefix of the recording, nothing repeated");
}

/// A sink with one call per part, as a C write callback: `fail_write` counts the parts.
struct Parts(Flaky);

impl Sink for Parts {
    fn write(&mut self, b: &[u8]) -> virel_writer::Result<()> {
        self.0.write(b)
    }
    fn can_patch(&self) -> bool {
        false
    }
    fn patch(&mut self, _: u64, _: &[u8]) -> virel_writer::Result<()> {
        Err(Error::NotSeekable)
    }
}

#[test]
fn a_container_record_cut_between_its_parts_ends_the_writing() {
    for (part, expected) in [(1, vec![Error::Io]), (2, vec![Error::Torn, Error::Torn])] {
        let (mut out, mut meta) = ([0u8; 4096], [0u8; 4096]);
        let sink = Flaky::new();
        let fail = sink.fail_write.clone();
        let o = ContainerOptions { container_id: 1, stream_id: 1, format: "virel", label: None };
        let sink = ContainerSink::new(Parts(sink), &o).unwrap();
        let mut w = Writer::new(sink, &mut out, &mut meta).unwrap();
        define(&mut w);
        w.begin_chunk(&opts(true)).unwrap();
        body(&mut w, 3);
        fail.set(part);
        let mut errors = Vec::new();
        for _ in 0..2 {
            errors.extend(w.end_chunk(5, false, true).err());
        }
        assert_eq!(errors, expected, "part {part}");
        let finished = w.sink_mut().finish();
        assert_eq!(finished.is_ok(), part == 1, "part {part}");
        if part == 1 {
            // STREAM, DATA, DATA (STREAM_END), MANIFEST, END: the record written once
            assert_eq!(records(&w.sink().inner().0.data).len(), 5);
        }
    }
}

#[test]
fn a_failed_begin_chunk_leaves_no_chunk_open() {
    // the metadata is larger than the output buffer: it goes straight to the sink
    let (mut out, mut meta) = ([0u8; 256], [0u8; 4096]);
    let sink = Flaky::new();
    let fail = sink.fail_write.clone();
    let mut w = Writer::new(sink, &mut out, &mut meta).unwrap();
    define(&mut w);
    fail.set(1);
    assert_eq!(w.begin_chunk(&opts(false)), Err(Error::Io));
    assert!(!w.in_chunk());
    w.begin_chunk(&opts(false)).unwrap();
    body(&mut w, 3);
    w.end_chunk(5, true, true).unwrap();
    let c = chunks(&w.sink().data);
    assert_eq!(c.len(), 1);
    assert_eq!(c[0].events.iter().filter(|e| e.type_id == EVENT).count(), 3);
}

#[test]
fn one_failed_write_loses_one_event_when_only_end_event_is_checked() {
    let (mut out, mut meta) = ([0u8; 512], [0u8; 4096]);
    let sink = Flaky::new();
    let fail = sink.fail_write.clone();
    let mut w = Writer::new(sink, &mut out, &mut meta).unwrap();
    define(&mut w);
    w.begin_chunk(&opts(true)).unwrap();
    fail.set(1);
    let mut lost = 0;
    for i in 0..1000 {
        let _ = w.begin_event(EVENT);
        w.put_long(i);
        w.put_string_ref(0);
        w.put_string("hi");
        lost += w.end_event().is_err() as u32;
    }
    assert_eq!(fail.get(), 0, "the write did fail");
    assert_eq!(lost, 1);
}

#[test]
fn a_chunk_ends_when_its_last_record_fills_the_buffer() {
    for len in 380..512 {
        let (mut out, mut meta) = ([0u8; 512], [0u8; 4096]);
        let mut w = Writer::new(Flaky::new(), &mut out, &mut meta).unwrap();
        define(&mut w);
        w.begin_chunk(&opts(false)).unwrap();
        w.flush().unwrap();
        w.begin_event(EVENT).unwrap();
        w.put_long(1);
        w.put_string_ref(0);
        w.put_string(&"x".repeat(len));
        if w.end_event().is_err() {
            assert!(len > 490, "fits until the buffer is full: {len}");
            return;
        }
        w.end_chunk(5, true, true).unwrap_or_else(|e| panic!("{len}: {e:?}"));
        assert_eq!(chunks(&w.sink().data).len(), 1);
    }
    panic!("the buffer never filled");
}
