//! Byte-level checks of what the writer produces, read back with a small decoder written from
//! the spec (VIREL doc/TraceContainerFormat.md §3, §3.9, §4), independent of the writer's code.
//! End-to-end decoding by Jafar's Go and Java readers is in examples/ and the CI workflow.

use std::io::Cursor;
use virel_writer::{
    crc32c, ChunkOptions, ContainerOptions, ContainerSink, Error, FieldDef, IoSink, MemorySink,
    Sink, StreamSink, Writer, FIELD_ARRAY, FIELD_POOLED, TYPE_END_OF_PARTITION,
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
    w.begin_snapshot(false).unwrap();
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
    w.begin_snapshot(true).unwrap();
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
    assert_eq!(w.define_class(&long_name, 1, None, &[]), Err(Error::MetadataFull));
    w.define_class("long", LONG, None, &[]).unwrap();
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
    kind: u16,
    stream: u32,
    seq: u32,
    flags: u8,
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
    assert_eq!(recs.last().unwrap().kind, 4, "END last");
    assert_eq!(recs.last().unwrap().payload, vec![0; 8], "no manifest");
    // the stream's bytes are exactly the bare chunk stream
    let stream: Vec<u8> = data_recs.iter().flat_map(|r| r.payload.iter().copied()).collect();
    assert_eq!(stream, bare);
}
