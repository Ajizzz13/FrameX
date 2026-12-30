//! Fragmented MP4 writer for FrameX.
//!
//! The init segment (`ftyp` + `moov`) is written first so recordings start
//! playing without a trailing metadata scan. Every sample becomes its own
//! `moof` + `mdat` fragment, which keeps decode timestamps exact for variable
//! frame rate video and makes instant replay extraction trivial: a replay file
//! is the same header followed by the selected fragments.

#[cfg(test)]
use std::borrow::Cow;
use std::fmt;
use std::io::Write;

pub const VIDEO_TIMESCALE: u32 = 1_000_000;
pub const MOVIE_TIMESCALE: u32 = 1_000;
pub const AUDIO_FRAME_SAMPLES: u32 = 1024;

const SYNC_SAMPLE_FLAGS: u32 = 0x0200_0000;
const NON_SYNC_SAMPLE_FLAGS: u32 = 0x0101_0000;

#[derive(Debug)]
pub enum MuxError {
    Io(std::io::Error),
    InvalidConfig(String),
}

impl fmt::Display for MuxError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            MuxError::Io(err) => write!(f, "muxer I/O error: {err}"),
            MuxError::InvalidConfig(msg) => write!(f, "invalid muxer config: {msg}"),
        }
    }
}

impl std::error::Error for MuxError {}

impl From<std::io::Error> for MuxError {
    fn from(value: std::io::Error) -> Self {
        MuxError::Io(value)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VideoConfig {
    /// MediaCodec MIME type, for example `video/hevc` or `video/avc`.
    pub mime: String,
    pub width: u16,
    pub height: u16,
    /// HEVC: hvcC record or Annex B / length-prefixed parameter sets. H.264: SPS, Annex B or raw.
    pub csd0: Vec<u8>,
    /// HEVC: optional extra parameter sets. H.264: PPS, Annex B or raw.
    pub csd1: Vec<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AudioConfig {
    pub mime: String,
    pub sample_rate: u32,
    pub channels: u16,
    /// AudioSpecificConfig from the AAC encoder (`csd-0`).
    pub asc: Vec<u8>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum VideoCodec {
    Hevc,
    Avc,
}

impl VideoCodec {
    fn from_mime(mime: &str) -> Result<Self, MuxError> {
        let lower = mime.to_ascii_lowercase();
        if lower.contains("hevc") || lower.contains("h265") {
            Ok(VideoCodec::Hevc)
        } else if lower.contains("avc") || lower.contains("h264") {
            Ok(VideoCodec::Avc)
        } else {
            Err(MuxError::InvalidConfig(format!(
                "unsupported video mime type: {mime}"
            )))
        }
    }

    fn sample_entry_type(self) -> &'static [u8; 4] {
        match self {
            VideoCodec::Hevc => b"hvc1",
            VideoCodec::Avc => b"avc1",
        }
    }
}

fn push_u16(buf: &mut Vec<u8>, value: u16) {
    buf.extend_from_slice(&value.to_be_bytes());
}

fn push_u32(buf: &mut Vec<u8>, value: u32) {
    buf.extend_from_slice(&value.to_be_bytes());
}

fn push_u64(buf: &mut Vec<u8>, value: u64) {
    buf.extend_from_slice(&value.to_be_bytes());
}

fn bbox(kind: &[u8; 4], payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(8 + payload.len());
    push_u32(&mut out, (8 + payload.len()) as u32);
    out.extend_from_slice(kind);
    out.extend_from_slice(payload);
    out
}

fn full_box(kind: &[u8; 4], version: u8, flags: u32, payload: &[u8]) -> Vec<u8> {
    let mut body = Vec::with_capacity(4 + payload.len());
    push_u32(&mut body, ((version as u32) << 24) | (flags & 0x00ff_ffff));
    body.extend_from_slice(payload);
    bbox(kind, &body)
}

fn write_matrix(buf: &mut Vec<u8>) {
    for value in [0x0001_0000u32, 0, 0, 0, 0x0001_0000, 0, 0, 0, 0x4000_0000] {
        push_u32(buf, value);
    }
}

fn descriptor(tag: u8, payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(6 + payload.len());
    out.push(tag);
    let len = payload.len();
    if len < 0x80 {
        out.push(len as u8);
    } else if len < 0x4000 {
        out.push(0x80 | ((len >> 7) as u8 & 0x7f));
        out.push((len & 0x7f) as u8);
    } else if len < 0x0020_0000 {
        out.push(0x80 | ((len >> 14) as u8 & 0x7f));
        out.push(0x80 | ((len >> 7) as u8 & 0x7f));
        out.push((len & 0x7f) as u8);
    } else {
        out.push(0x80 | ((len >> 21) as u8 & 0x7f));
        out.push(0x80 | ((len >> 14) as u8 & 0x7f));
        out.push(0x80 | ((len >> 7) as u8 & 0x7f));
        out.push((len & 0x7f) as u8);
    }
    out.extend_from_slice(payload);
    out
}

fn strip_annexb(nal: &[u8]) -> &[u8] {
    if nal.starts_with(&[0, 0, 0, 1]) {
        &nal[4..]
    } else if nal.starts_with(&[0, 0, 1]) {
        &nal[3..]
    } else {
        nal
    }
}

fn split_annexb(data: &[u8]) -> Vec<&[u8]> {
    let mut starts = Vec::new();
    let mut i = 0usize;
    while i + 3 <= data.len() {
        if data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 {
            starts.push((i, 3usize));
            i += 3;
        } else if i + 4 <= data.len()
            && data[i] == 0
            && data[i + 1] == 0
            && data[i + 2] == 0
            && data[i + 3] == 1
        {
            starts.push((i, 4usize));
            i += 4;
        } else {
            i += 1;
        }
    }
    let mut nals = Vec::new();
    for (idx, (start, prefix)) in starts.iter().enumerate() {
        let body_start = start + prefix;
        let body_end = starts
            .get(idx + 1)
            .map(|(next, _)| *next)
            .unwrap_or(data.len());
        if body_end > body_start {
            nals.push(&data[body_start..body_end]);
        }
    }
    if nals.is_empty() && !data.is_empty() {
        nals.push(data);
    }
    nals
}

/// Builds an AVCDecoderConfigurationRecord from SPS and PPS NAL units.
pub fn build_avcc(sps: &[u8], pps: &[u8]) -> Result<Vec<u8>, MuxError> {
    let sps = strip_annexb(sps);
    let pps = strip_annexb(pps);
    if sps.len() < 4 {
        return Err(MuxError::InvalidConfig(
            "H.264 SPS must contain at least 4 bytes".into(),
        ));
    }
    if pps.is_empty() {
        return Err(MuxError::InvalidConfig("H.264 PPS is empty".into()));
    }
    let mut out = Vec::with_capacity(16 + sps.len() + pps.len());
    out.push(1);
    out.push(sps[1]);
    out.push(sps[2]);
    out.push(sps[3]);
    out.push(0xff); // 6 bits reserved + lengthSizeMinusOne (4 bytes)
    out.push(0xe1); // 3 bits reserved + numOfSequenceParameterSets = 1
    push_u16(&mut out, sps.len() as u16);
    out.extend_from_slice(sps);
    out.push(1); // numOfPictureParameterSets
    push_u16(&mut out, pps.len() as u16);
    out.extend_from_slice(pps);
    Ok(out)
}

fn starts_with_start_code(data: &[u8]) -> bool {
    data.starts_with(&[0, 0, 0, 1]) || data.starts_with(&[0, 0, 1])
}

fn contains_start_code(data: &[u8]) -> bool {
    data.windows(3).any(|window| window == [0, 0, 1])
}

fn trim_trailing_zeros(mut nal: &[u8]) -> &[u8] {
    while nal.len() > 1 && nal.last() == Some(&0) {
        nal = &nal[..nal.len() - 1];
    }
    nal
}

fn is_valid_length_prefixed(data: &[u8]) -> bool {
    if data.len() < 5 {
        return false;
    }
    let mut pos = 0usize;
    let mut count = 0usize;
    while pos + 4 <= data.len() {
        let length =
            u32::from_be_bytes([data[pos], data[pos + 1], data[pos + 2], data[pos + 3]]) as usize;
        if length == 0 {
            return false;
        }
        pos += 4;
        if length > data.len() - pos {
            return false;
        }
        pos += length;
        count += 1;
    }
    count > 0 && pos == data.len()
}

#[cfg(test)]
fn annexb_to_length_prefixed(data: &[u8]) -> Vec<u8> {
    let nals = split_annexb(data);
    let mut out = Vec::with_capacity(data.len() + nals.len() * 4);
    for nal in nals {
        if nal.is_empty() {
            continue;
        }
        push_u32(&mut out, nal.len() as u32);
        out.extend_from_slice(nal);
    }
    out
}

fn for_each_annexb_nal<F>(data: &[u8], mut f: F)
where
    F: FnMut(&[u8]),
{
    let mut i = 0usize;
    let mut nal_start: Option<usize> = None;
    let mut any = false;
    while i + 3 <= data.len() {
        let prefix = if i + 4 <= data.len()
            && data[i] == 0
            && data[i + 1] == 0
            && data[i + 2] == 0
            && data[i + 3] == 1
        {
            4usize
        } else if data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 {
            3usize
        } else {
            0usize
        };
        if prefix > 0 {
            if let Some(start) = nal_start {
                if i > start {
                    f(&data[start..i]);
                    any = true;
                }
            }
            i += prefix;
            nal_start = Some(i);
        } else {
            i += 1;
        }
    }
    if let Some(start) = nal_start {
        if data.len() > start {
            f(&data[start..]);
            any = true;
        }
    }
    if !any && !data.is_empty() && nal_start.is_none() {
        f(data);
    }
}

fn append_annexb_as_length_prefixed(data: &[u8], out: &mut Vec<u8>) -> usize {
    let before = out.len();
    out.reserve(data.len() + 16);
    for_each_annexb_nal(data, |nal| {
        if !nal.is_empty() {
            push_u32(out, nal.len() as u32);
            out.extend_from_slice(nal);
        }
    });
    out.len() - before
}

/// Converts Annex B access units directly into `out` in 4-byte length-prefixed
/// MP4 format without allocating intermediate per-frame vectors.
fn append_normalized_video_sample(data: &[u8], out: &mut Vec<u8>) -> usize {
    if data.is_empty() {
        return 0;
    }
    if data.starts_with(&[0, 0, 0, 1]) {
        return append_annexb_as_length_prefixed(data, out);
    }
    if is_valid_length_prefixed(data) {
        out.extend_from_slice(data);
        return data.len();
    }
    if data.starts_with(&[0, 0, 1]) || contains_start_code(data) {
        return append_annexb_as_length_prefixed(data, out);
    }
    out.extend_from_slice(data);
    data.len()
}

/// Converts Annex B access units to the 4 byte length prefixed form expected
/// inside MP4 samples. Already length prefixed or unrecognized buffers pass
/// through unchanged.
#[cfg(test)]
fn normalize_video_sample(data: &[u8]) -> Cow<'_, [u8]> {
    if data.is_empty() {
        return Cow::Borrowed(data);
    }
    if data.starts_with(&[0, 0, 0, 1]) {
        return Cow::Owned(annexb_to_length_prefixed(data));
    }
    if is_valid_length_prefixed(data) {
        return Cow::Borrowed(data);
    }
    if data.starts_with(&[0, 0, 1]) || contains_start_code(data) {
        return Cow::Owned(annexb_to_length_prefixed(data));
    }
    Cow::Borrowed(data)
}

fn is_hvcc_record(csd0: &[u8]) -> bool {
    csd0.len() >= 23 && csd0[0] == 1 && !starts_with_start_code(csd0)
}

fn hevc_nal_type(nal: &[u8]) -> Option<u8> {
    nal.first().map(|byte| (byte >> 1) & 0x3f)
}

fn remove_emulation_prevention(payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(payload.len());
    let mut zeros = 0usize;
    for &byte in payload {
        if zeros >= 2 && byte == 0x03 {
            zeros = 0;
            continue;
        }
        out.push(byte);
        if byte == 0 {
            zeros += 1;
        } else {
            zeros = 0;
        }
    }
    out
}

struct BitReader<'a> {
    data: &'a [u8],
    bit_pos: usize,
}

impl<'a> BitReader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self { data, bit_pos: 0 }
    }

    fn read_bits(&mut self, count: u32) -> Option<u64> {
        if count > 64 {
            return None;
        }
        let mut value = 0u64;
        for _ in 0..count {
            let byte = *self.data.get(self.bit_pos / 8)?;
            let bit = (byte >> (7 - (self.bit_pos % 8))) & 1;
            value = (value << 1) | u64::from(bit);
            self.bit_pos += 1;
        }
        Some(value)
    }
}

struct HevcPtl {
    profile_space: u8,
    tier_flag: u8,
    profile_idc: u8,
    compat_flags: u32,
    constraint: u64,
    level_idc: u8,
    max_sub_layers_minus1: u8,
    temporal_id_nested: bool,
}

fn hevc_sps_ptl(sps: &[u8]) -> Result<HevcPtl, MuxError> {
    if sps.len() < 4 {
        return Err(MuxError::InvalidConfig(
            "HEVC SPS is too short to contain profile_tier_level".into(),
        ));
    }
    let rbsp = remove_emulation_prevention(&sps[2..]);
    let mut reader = BitReader::new(&rbsp);
    let read = |reader: &mut BitReader<'_>, count: u32| {
        reader.read_bits(count).ok_or_else(|| {
            MuxError::InvalidConfig("HEVC SPS ended inside profile_tier_level".into())
        })
    };
    let _vps_id = read(&mut reader, 4)?;
    let max_sub_layers_minus1 = read(&mut reader, 3)? as u8;
    let temporal_id_nested = read(&mut reader, 1)? != 0;
    let profile_space = read(&mut reader, 2)? as u8;
    let tier_flag = read(&mut reader, 1)? as u8;
    let profile_idc = read(&mut reader, 5)? as u8;
    let compat_flags = read(&mut reader, 32)? as u32;
    let constraint = read(&mut reader, 48)?;
    let level_idc = read(&mut reader, 8)? as u8;
    Ok(HevcPtl {
        profile_space,
        tier_flag,
        profile_idc,
        compat_flags,
        constraint,
        level_idc,
        max_sub_layers_minus1,
        temporal_id_nested,
    })
}

fn hevc_length_prefixed_nals(data: &[u8]) -> Vec<&[u8]> {
    let mut out = Vec::new();
    let mut pos = 0usize;
    while pos + 4 <= data.len() {
        let length =
            u32::from_be_bytes([data[pos], data[pos + 1], data[pos + 2], data[pos + 3]]) as usize;
        pos += 4;
        if length == 0 || length > data.len() - pos {
            break;
        }
        out.push(&data[pos..pos + length]);
        pos += length;
    }
    out
}

fn collect_hevc_parameter_sets<'a>(
    chunk: &'a [u8],
    vps: &mut Vec<&'a [u8]>,
    sps: &mut Vec<&'a [u8]>,
    pps: &mut Vec<&'a [u8]>,
) {
    if chunk.is_empty() {
        return;
    }
    let nals: Vec<&[u8]> = if chunk.starts_with(&[0, 0, 0, 1]) {
        split_annexb(chunk)
    } else if is_valid_length_prefixed(chunk) {
        hevc_length_prefixed_nals(chunk)
    } else if starts_with_start_code(chunk) || contains_start_code(chunk) {
        split_annexb(chunk)
    } else {
        vec![chunk]
    };
    for raw in nals {
        let nal = trim_trailing_zeros(raw);
        if nal.len() < 2 {
            continue;
        }
        match hevc_nal_type(nal) {
            Some(32) if !vps.contains(&nal) => vps.push(nal),
            Some(33) if !sps.contains(&nal) => sps.push(nal),
            Some(34) if !pps.contains(&nal) => pps.push(nal),
            _ => {}
        }
    }
}

fn build_hvcc_from_chunks(csd0: &[u8], csd1: &[u8]) -> Result<Vec<u8>, MuxError> {
    let mut vps: Vec<&[u8]> = Vec::new();
    let mut sps: Vec<&[u8]> = Vec::new();
    let mut pps: Vec<&[u8]> = Vec::new();
    for chunk in [csd0, csd1] {
        collect_hevc_parameter_sets(chunk, &mut vps, &mut sps, &mut pps);
    }
    let sps_nal = *sps.first().ok_or_else(|| {
        MuxError::InvalidConfig("HEVC csd does not contain an SPS NAL unit".into())
    })?;
    if vps.is_empty() {
        return Err(MuxError::InvalidConfig(
            "HEVC csd does not contain a VPS NAL unit".into(),
        ));
    }
    if pps.is_empty() {
        return Err(MuxError::InvalidConfig(
            "HEVC csd does not contain a PPS NAL unit".into(),
        ));
    }
    let ptl = hevc_sps_ptl(sps_nal)?;

    let array_count = [vps.as_slice(), sps.as_slice(), pps.as_slice()]
        .iter()
        .filter(|list| !list.is_empty())
        .count();
    let mut out = Vec::with_capacity(128);
    out.push(1); // configurationVersion
    out.push((ptl.profile_space << 6) | (ptl.tier_flag << 5) | ptl.profile_idc);
    out.extend_from_slice(&ptl.compat_flags.to_be_bytes());
    for shift in [40u32, 32, 24, 16, 8, 0] {
        out.push(((ptl.constraint >> shift) & 0xff) as u8);
    }
    out.push(ptl.level_idc);
    out.extend_from_slice(&[0xf0, 0x00, 0xfc, 0xfd, 0xf8, 0xf8, 0x00, 0x00]);
    let temporal_layers = (ptl.max_sub_layers_minus1 + 1).min(7);
    out.push(
        (temporal_layers << 3) | ((u8::from(ptl.temporal_id_nested)) << 2) | 0x03, // lengthSizeMinusOne = 3
    );
    out.push(array_count as u8);
    for (nal_type, list) in [(32u8, &vps), (33u8, &sps), (34u8, &pps)] {
        if list.is_empty() {
            continue;
        }
        out.push(0x80 | nal_type); // array_completeness = 1
        push_u16(&mut out, list.len() as u16);
        for nal in list {
            push_u16(&mut out, nal.len() as u16);
            out.extend_from_slice(nal);
        }
    }
    Ok(out)
}

/// Normalizes codec specific data into the form stored in the sample entry.
/// HEVC parameter sets in Annex B form are converted to an hvcC record.
pub fn normalize_video_config(video: &VideoConfig) -> Result<VideoConfig, MuxError> {
    let codec = VideoCodec::from_mime(&video.mime)?;
    match codec {
        VideoCodec::Avc => Ok(video.clone()),
        VideoCodec::Hevc => {
            if is_hvcc_record(&video.csd0) {
                return Ok(video.clone());
            }
            let hvcc = build_hvcc_from_chunks(&video.csd0, &video.csd1)?;
            Ok(VideoConfig {
                mime: video.mime.clone(),
                width: video.width,
                height: video.height,
                csd0: hvcc,
                csd1: Vec::new(),
            })
        }
    }
}

fn build_esds(asc: &[u8]) -> Vec<u8> {
    let mut decoder_config = Vec::with_capacity(13 + asc.len());
    decoder_config.push(0x40); // MPEG-4 audio
    decoder_config.push(0x15); // audio stream
    decoder_config.extend_from_slice(&[0x00, 0x03, 0x00]); // bufferSizeDB
    push_u32(&mut decoder_config, 0); // maxBitrate
    push_u32(&mut decoder_config, 0); // avgBitrate
    if !asc.is_empty() {
        decoder_config.extend_from_slice(&descriptor(0x05, asc));
    }

    let mut es = Vec::with_capacity(16 + decoder_config.len());
    push_u16(&mut es, 0); // ES_ID
    es.push(0); // flags
    es.extend_from_slice(&descriptor(0x04, &decoder_config));
    es.extend_from_slice(&descriptor(0x06, &[0x02]));

    full_box(b"esds", 0, 0, &descriptor(0x03, &es))
}

fn video_sample_entry(video: &VideoConfig) -> Result<Vec<u8>, MuxError> {
    if video.width == 0 || video.height == 0 {
        return Err(MuxError::InvalidConfig("video size is zero".into()));
    }
    let normalized = normalize_video_config(video)?;
    let codec = VideoCodec::from_mime(&normalized.mime)?;
    let child = match codec {
        VideoCodec::Hevc => bbox(b"hvcC", &normalized.csd0),
        VideoCodec::Avc => {
            let sps_list = split_annexb(&normalized.csd0);
            let sps = sps_list
                .first()
                .ok_or_else(|| MuxError::InvalidConfig("H.264 SPS missing".into()))?;
            let pps_owned: Vec<&[u8]>;
            let pps = if !normalized.csd1.is_empty() {
                pps_owned = split_annexb(&normalized.csd1);
                *pps_owned
                    .first()
                    .ok_or_else(|| MuxError::InvalidConfig("H.264 PPS missing".into()))?
            } else {
                *sps_list
                    .get(1)
                    .ok_or_else(|| MuxError::InvalidConfig("H.264 PPS missing".into()))?
            };
            let avcc = build_avcc(sps, pps)?;
            bbox(b"avcC", &avcc)
        }
    };

    let mut payload = Vec::with_capacity(78 + child.len());
    payload.extend_from_slice(&[0u8; 6]);
    push_u16(&mut payload, 1); // data_reference_index
    payload.extend_from_slice(&[0u8; 16]);
    push_u16(&mut payload, video.width);
    push_u16(&mut payload, video.height);
    push_u32(&mut payload, 0x0048_0000); // 72 dpi
    push_u32(&mut payload, 0x0048_0000);
    push_u32(&mut payload, 0);
    push_u16(&mut payload, 1); // frame_count
    payload.extend_from_slice(&[0u8; 32]); // compressorname
    push_u16(&mut payload, 0x0018); // depth
    push_u16(&mut payload, 0xffff); // pre_defined = -1
    payload.extend_from_slice(&child);
    Ok(bbox(codec.sample_entry_type(), &payload))
}

fn audio_sample_entry(audio: &AudioConfig) -> Result<Vec<u8>, MuxError> {
    if audio.sample_rate == 0 || audio.channels == 0 {
        return Err(MuxError::InvalidConfig(
            "audio sample rate and channels must be non-zero".into(),
        ));
    }
    let esds = build_esds(&audio.asc);
    let mut payload = Vec::with_capacity(28 + esds.len());
    payload.extend_from_slice(&[0u8; 6]);
    push_u16(&mut payload, 1); // data_reference_index
    payload.extend_from_slice(&[0u8; 8]);
    push_u16(&mut payload, audio.channels);
    push_u16(&mut payload, 16); // samplesize
    push_u16(&mut payload, 0);
    push_u16(&mut payload, 0);
    push_u32(&mut payload, audio.sample_rate << 16);
    payload.extend_from_slice(&esds);
    Ok(bbox(b"mp4a", &payload))
}

fn dref_box() -> Vec<u8> {
    let url = full_box(b"url ", 0, 1, &[]);
    let mut payload = Vec::with_capacity(4 + url.len());
    push_u32(&mut payload, 1);
    payload.extend_from_slice(&url);
    bbox(b"dinf", &full_box(b"dref", 0, 0, &payload))
}

fn stbl_box(sample_entry: &[u8]) -> Vec<u8> {
    let mut stsd_payload = Vec::with_capacity(4 + sample_entry.len());
    push_u32(&mut stsd_payload, 1);
    stsd_payload.extend_from_slice(sample_entry);
    let stsd = full_box(b"stsd", 0, 0, &stsd_payload);
    let stts = full_box(b"stts", 0, 0, &[0, 0, 0, 0]);
    let stsc = full_box(b"stsc", 0, 0, &[0, 0, 0, 0]);
    let stsz = full_box(b"stsz", 0, 0, &[0, 0, 0, 0, 0, 0, 0, 0]);
    let stco = full_box(b"stco", 0, 0, &[0, 0, 0, 0]);
    let mut payload = Vec::new();
    for part in [stsd, stts, stsc, stsz, stco] {
        payload.extend_from_slice(&part);
    }
    bbox(b"stbl", &payload)
}

fn trak_box(
    track_id: u32,
    timescale: u32,
    is_video: bool,
    width: u16,
    height: u16,
    sample_entry: &[u8],
) -> Vec<u8> {
    let mut tkhd_payload = Vec::with_capacity(80);
    push_u32(&mut tkhd_payload, 0); // creation_time
    push_u32(&mut tkhd_payload, 0); // modification_time
    push_u32(&mut tkhd_payload, track_id);
    push_u32(&mut tkhd_payload, 0); // reserved
    push_u32(&mut tkhd_payload, 0); // duration (fragmented)
    push_u32(&mut tkhd_payload, 0);
    push_u32(&mut tkhd_payload, 0);
    push_u16(&mut tkhd_payload, 0); // layer
    push_u16(&mut tkhd_payload, 0); // alternate_group
    push_u16(&mut tkhd_payload, if is_video { 0 } else { 0x0100 });
    push_u16(&mut tkhd_payload, 0);
    write_matrix(&mut tkhd_payload);
    push_u32(
        &mut tkhd_payload,
        if is_video { (width as u32) << 16 } else { 0 },
    );
    push_u32(
        &mut tkhd_payload,
        if is_video { (height as u32) << 16 } else { 0 },
    );
    let tkhd = full_box(b"tkhd", 0, 3, &tkhd_payload);

    let mut mdhd_payload = Vec::with_capacity(20);
    push_u32(&mut mdhd_payload, 0);
    push_u32(&mut mdhd_payload, 0);
    push_u32(&mut mdhd_payload, timescale);
    push_u32(&mut mdhd_payload, 0);
    push_u16(&mut mdhd_payload, 0x55c4); // "und"
    push_u16(&mut mdhd_payload, 0);
    let mdhd = full_box(b"mdhd", 0, 0, &mdhd_payload);

    let handler_name: &[u8] = if is_video {
        b"VideoHandler\0"
    } else {
        b"SoundHandler\0"
    };
    let mut hdlr_payload = Vec::with_capacity(20 + handler_name.len());
    push_u32(&mut hdlr_payload, 0);
    hdlr_payload.extend_from_slice(if is_video { b"vide" } else { b"soun" });
    hdlr_payload.extend_from_slice(&[0u8; 12]);
    hdlr_payload.extend_from_slice(handler_name);
    let hdlr = full_box(b"hdlr", 0, 0, &hdlr_payload);

    let media_header = if is_video {
        full_box(b"vmhd", 0, 1, &[0u8; 8])
    } else {
        full_box(b"smhd", 0, 0, &[0u8; 4])
    };
    let mut minf_payload = Vec::new();
    minf_payload.extend_from_slice(&media_header);
    minf_payload.extend_from_slice(&dref_box());
    minf_payload.extend_from_slice(&stbl_box(sample_entry));
    let minf = bbox(b"minf", &minf_payload);

    let mut mdia_payload = Vec::new();
    mdia_payload.extend_from_slice(&mdhd);
    mdia_payload.extend_from_slice(&hdlr);
    mdia_payload.extend_from_slice(&minf);
    let mdia = bbox(b"mdia", &mdia_payload);

    let mut trak_payload = Vec::new();
    trak_payload.extend_from_slice(&tkhd);
    trak_payload.extend_from_slice(&mdia);
    bbox(b"trak", &trak_payload)
}

fn trex_box(track_id: u32) -> Vec<u8> {
    let mut payload = Vec::with_capacity(20);
    push_u32(&mut payload, track_id);
    push_u32(&mut payload, 1); // default_sample_description_index
    push_u32(&mut payload, 0); // default_sample_duration
    push_u32(&mut payload, 0); // default_sample_size
    push_u32(&mut payload, 0); // default_sample_flags
    full_box(b"trex", 0, 0, &payload)
}

/// Builds the `ftyp` + `moov` init segment for one video track and optional audio track.
pub fn build_init_segment(
    video: &VideoConfig,
    audio: Option<&AudioConfig>,
) -> Result<Vec<u8>, MuxError> {
    let video_entry = video_sample_entry(video)?;
    let audio_entry = match audio {
        Some(cfg) => Some(audio_sample_entry(cfg)?),
        None => None,
    };

    let mut ftyp_payload = Vec::with_capacity(24);
    ftyp_payload.extend_from_slice(b"isom");
    push_u32(&mut ftyp_payload, 512);
    for brand in [b"isom", b"iso6", b"mp41"] {
        ftyp_payload.extend_from_slice(brand);
    }
    let ftyp = bbox(b"ftyp", &ftyp_payload);

    let mut mvhd_payload = Vec::with_capacity(96);
    push_u32(&mut mvhd_payload, 0);
    push_u32(&mut mvhd_payload, 0);
    push_u32(&mut mvhd_payload, MOVIE_TIMESCALE);
    push_u32(&mut mvhd_payload, 0);
    push_u32(&mut mvhd_payload, 0x0001_0000); // rate 1.0
    push_u16(&mut mvhd_payload, 0x0100); // volume 1.0
    mvhd_payload.extend_from_slice(&[0u8; 10]);
    write_matrix(&mut mvhd_payload);
    mvhd_payload.extend_from_slice(&[0u8; 24]);
    let next_track_id = if audio.is_some() { 3 } else { 2 };
    push_u32(&mut mvhd_payload, next_track_id);
    let mvhd = full_box(b"mvhd", 0, 0, &mvhd_payload);

    let video_trak = trak_box(
        1,
        VIDEO_TIMESCALE,
        true,
        video.width,
        video.height,
        &video_entry,
    );
    let audio_trak = match (&audio_entry, audio) {
        (Some(entry), Some(cfg)) => Some((entry, cfg.sample_rate)),
        _ => None,
    };

    let mut moov_payload = Vec::new();
    moov_payload.extend_from_slice(&mvhd);
    moov_payload.extend_from_slice(&video_trak);
    if let Some((entry, sample_rate)) = audio_trak {
        let channels_trak = trak_box(2, sample_rate, false, 0, 0, entry);
        moov_payload.extend_from_slice(&channels_trak);
    }
    let mut mvex_payload = Vec::new();
    mvex_payload.extend_from_slice(&trex_box(1));
    if audio.is_some() {
        mvex_payload.extend_from_slice(&trex_box(2));
    }
    moov_payload.extend_from_slice(&bbox(b"mvex", &mvex_payload));
    let moov = bbox(b"moov", &moov_payload);

    let mut out = Vec::with_capacity(ftyp.len() + moov.len());
    out.extend_from_slice(&ftyp);
    out.extend_from_slice(&moov);
    Ok(out)
}

const MAX_VIDEO_BATCH_SAMPLES: usize = 64;
const MAX_VIDEO_BATCH_SPAN_US: u64 = 1_500_000;
const MAX_AUDIO_BATCH_SAMPLES: usize = 64;
const MAX_AUDIO_BATCH_SPAN_TICKS: u64 = 96_000;

struct QueuedSample {
    duration: u32,
    size: u32,
    flags: Option<u32>,
}

struct TrackBatch {
    samples: Vec<QueuedSample>,
    payload: Vec<u8>,
    first_dts: u64,
    expected_next_dts: u64,
}

impl TrackBatch {
    fn new(payload_cap: usize) -> Self {
        Self {
            samples: Vec::with_capacity(MAX_VIDEO_BATCH_SAMPLES),
            payload: Vec::with_capacity(payload_cap),
            first_dts: 0,
            expected_next_dts: 0,
        }
    }

    fn is_empty(&self) -> bool {
        self.samples.is_empty()
    }

    fn clear(&mut self) {
        self.samples.clear();
        self.payload.clear();
        self.first_dts = 0;
        self.expected_next_dts = 0;
    }
}

fn write_full_box_header(buf: &mut Vec<u8>, size: u32, kind: &[u8; 4], version: u8, flags: u32) {
    push_u32(buf, size);
    buf.extend_from_slice(kind);
    push_u32(buf, ((version as u32) << 24) | (flags & 0x00ff_ffff));
}

fn write_batched_fragment<W: Write>(
    writer: &mut W,
    scratch_moof: &mut Vec<u8>,
    sequence: u32,
    track_id: u32,
    has_flags: bool,
    batch: &TrackBatch,
) -> Result<u64, MuxError> {
    if batch.is_empty() {
        return Ok(0);
    }
    let sample_count = batch.samples.len() as u32;
    let entry_bytes = if has_flags { 12usize } else { 8usize };
    let trun_flags: u32 = if has_flags {
        0x0000_0701 // data_offset | duration | size | sample_flags
    } else {
        0x0000_0301 // data_offset | duration | size
    };

    let mfhd_size = 16u32;
    let tfhd_size = 16u32;
    let tfdt_size = 20u32;
    let trun_size = 20u32 + sample_count * (entry_bytes as u32);
    let traf_size = 8u32 + tfhd_size + tfdt_size + trun_size;
    let moof_size = 8u32 + mfhd_size + traf_size;
    let data_offset = moof_size + 8u32;

    scratch_moof.clear();
    scratch_moof.reserve((moof_size as usize) + 8);

    // moof
    push_u32(scratch_moof, moof_size);
    scratch_moof.extend_from_slice(b"moof");

    // mfhd
    write_full_box_header(scratch_moof, mfhd_size, b"mfhd", 0, 0);
    push_u32(scratch_moof, sequence);

    // traf
    push_u32(scratch_moof, traf_size);
    scratch_moof.extend_from_slice(b"traf");

    // tfhd (default-base-is-moof)
    write_full_box_header(scratch_moof, tfhd_size, b"tfhd", 0, 0x0002_0000);
    push_u32(scratch_moof, track_id);

    // tfdt (version 1, 64-bit baseMediaDecodeTime)
    write_full_box_header(scratch_moof, tfdt_size, b"tfdt", 1, 0);
    push_u64(scratch_moof, batch.first_dts);

    // trun
    write_full_box_header(scratch_moof, trun_size, b"trun", 0, trun_flags);
    push_u32(scratch_moof, sample_count);
    push_u32(scratch_moof, data_offset);
    for sample in &batch.samples {
        push_u32(scratch_moof, sample.duration);
        push_u32(scratch_moof, sample.size);
        if has_flags {
            push_u32(scratch_moof, sample.flags.unwrap_or(NON_SYNC_SAMPLE_FLAGS));
        }
    }

    // mdat header
    let mdat_size = 8u32 + (batch.payload.len() as u32);
    push_u32(scratch_moof, mdat_size);
    scratch_moof.extend_from_slice(b"mdat");

    debug_assert_eq!(scratch_moof.len(), data_offset as usize);

    writer.write_all(scratch_moof)?;
    writer.write_all(&batch.payload)?;
    Ok((scratch_moof.len() + batch.payload.len()) as u64)
}

/// Streaming fragmented MP4 writer that batches contiguous samples per GOP /
/// time window to minimize moof/mdat overhead while keeping decode timestamps exact.
pub struct FragmentWriter<W: Write> {
    writer: W,
    audio: bool,
    audio_timescale: u32,
    next_sequence: u32,
    bytes_written: u64,
    video_batch: TrackBatch,
    audio_batch: TrackBatch,
    scratch_moof: Vec<u8>,
}

impl<W: Write> FragmentWriter<W> {
    pub fn new(
        mut writer: W,
        video: &VideoConfig,
        audio: Option<&AudioConfig>,
    ) -> Result<Self, MuxError> {
        let init = build_init_segment(video, audio)?;
        writer.write_all(&init)?;
        Ok(Self {
            writer,
            audio: audio.is_some(),
            audio_timescale: audio.map(|cfg| cfg.sample_rate).unwrap_or(48_000),
            next_sequence: 1,
            bytes_written: init.len() as u64,
            video_batch: TrackBatch::new(256 * 1024),
            audio_batch: TrackBatch::new(32 * 1024),
            scratch_moof: Vec::with_capacity(2048),
        })
    }

    fn flush_video_batch(&mut self) -> Result<(), MuxError> {
        if self.video_batch.is_empty() {
            return Ok(());
        }
        let written = write_batched_fragment(
            &mut self.writer,
            &mut self.scratch_moof,
            self.next_sequence,
            1,
            true,
            &self.video_batch,
        )?;
        self.next_sequence = self.next_sequence.wrapping_add(1);
        self.bytes_written += written;
        self.video_batch.clear();
        Ok(())
    }

    fn flush_audio_batch(&mut self) -> Result<(), MuxError> {
        if self.audio_batch.is_empty() {
            return Ok(());
        }
        let written = write_batched_fragment(
            &mut self.writer,
            &mut self.scratch_moof,
            self.next_sequence,
            2,
            false,
            &self.audio_batch,
        )?;
        self.next_sequence = self.next_sequence.wrapping_add(1);
        self.bytes_written += written;
        self.audio_batch.clear();
        Ok(())
    }

    fn flush_batches(&mut self) -> Result<(), MuxError> {
        self.flush_video_batch()?;
        self.flush_audio_batch()?;
        Ok(())
    }

    pub fn write_video(
        &mut self,
        pts_us: i64,
        duration_us: u32,
        is_sync: bool,
        data: &[u8],
    ) -> Result<(), MuxError> {
        if data.is_empty() {
            return Ok(());
        }
        let dts = pts_us.max(0) as u64;
        let dur = duration_us.max(1);

        if !self.video_batch.is_empty() {
            let need_flush = is_sync
                || self.video_batch.samples.len() >= MAX_VIDEO_BATCH_SAMPLES
                || dts != self.video_batch.expected_next_dts
                || dts.saturating_sub(self.video_batch.first_dts) >= MAX_VIDEO_BATCH_SPAN_US;
            if need_flush {
                self.flush_video_batch()?;
            }
        }

        let start_len = self.video_batch.payload.len();
        let sample_len = append_normalized_video_sample(data, &mut self.video_batch.payload);
        if sample_len == 0 {
            self.video_batch.payload.truncate(start_len);
            return Ok(());
        }

        if self.video_batch.is_empty() {
            self.video_batch.first_dts = dts;
        }
        self.video_batch.samples.push(QueuedSample {
            duration: dur,
            size: sample_len as u32,
            flags: Some(if is_sync {
                SYNC_SAMPLE_FLAGS
            } else {
                NON_SYNC_SAMPLE_FLAGS
            }),
        });
        self.video_batch.expected_next_dts = dts + dur as u64;
        Ok(())
    }

    /// Writes one AAC access unit. `pts_us` is converted into the audio track
    /// timescale, which equals the sample rate.
    pub fn write_audio(
        &mut self,
        pts_us: i64,
        sample_count: u32,
        data: &[u8],
    ) -> Result<(), MuxError> {
        if !self.audio || data.is_empty() {
            return Ok(());
        }
        let base = pts_us.max(0) as u128;
        let ticks = ((base * self.audio_timescale as u128 + 500_000) / 1_000_000) as u64;
        let dur = sample_count.max(1);

        if !self.audio_batch.is_empty() {
            let need_flush = self.audio_batch.samples.len() >= MAX_AUDIO_BATCH_SAMPLES
                || ticks.abs_diff(self.audio_batch.expected_next_dts) > 2
                || ticks.saturating_sub(self.audio_batch.first_dts) >= MAX_AUDIO_BATCH_SPAN_TICKS;
            if need_flush {
                self.flush_audio_batch()?;
            }
        }

        if self.audio_batch.is_empty() {
            self.audio_batch.first_dts = ticks;
            self.audio_batch.expected_next_dts = ticks;
        }
        self.audio_batch.payload.extend_from_slice(data);
        self.audio_batch.samples.push(QueuedSample {
            duration: dur,
            size: data.len() as u32,
            flags: None,
        });
        self.audio_batch.expected_next_dts += dur as u64;
        Ok(())
    }

    pub fn bytes_written(&self) -> u64 {
        self.bytes_written
    }

    pub fn flush(&mut self) -> Result<(), MuxError> {
        self.flush_batches()?;
        self.writer.flush()?;
        Ok(())
    }

    pub fn into_inner(mut self) -> W {
        let _ = self.flush_batches();
        self.writer
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_video_hevc() -> VideoConfig {
        VideoConfig {
            mime: "video/hevc".into(),
            width: 1080,
            height: 1920,
            csd0: vec![1u8; 24],
            csd1: Vec::new(),
        }
    }

    fn sample_video_avc() -> VideoConfig {
        let sps = [0u8, 0, 0, 1, 0x67, 0x64, 0x00, 0x1f, 0xac];
        let pps = [0u8, 0, 0, 1, 0x68, 0xee, 0x3c, 0x80];
        VideoConfig {
            mime: "video/avc".into(),
            width: 1280,
            height: 720,
            csd0: sps.to_vec(),
            csd1: pps.to_vec(),
        }
    }

    fn sample_audio() -> AudioConfig {
        AudioConfig {
            mime: "audio/mp4a-latm".into(),
            sample_rate: 48_000,
            channels: 2,
            asc: vec![0x11, 0x90],
        }
    }

    fn top_level_boxes(data: &[u8]) -> Vec<([u8; 4], usize, usize)> {
        let mut boxes = Vec::new();
        let mut pos = 0usize;
        while pos + 8 <= data.len() {
            let size = u32::from_be_bytes(data[pos..pos + 4].try_into().unwrap()) as usize;
            let kind: [u8; 4] = data[pos + 4..pos + 8].try_into().unwrap();
            assert!(size >= 8, "invalid box size at {pos}");
            assert!(pos + size <= data.len(), "box overruns buffer at {pos}");
            boxes.push((kind, pos, size));
            pos += size;
        }
        assert_eq!(pos, data.len(), "buffer has trailing bytes");
        boxes
    }

    fn find_child<'a>(parent: &'a [u8], kind: &[u8; 4]) -> Option<&'a [u8]> {
        let mut pos = 0usize;
        while pos + 8 <= parent.len() {
            let size = u32::from_be_bytes(parent[pos..pos + 4].try_into().unwrap()) as usize;
            if &parent[pos + 4..pos + 8] == kind {
                return Some(&parent[pos + 8..pos + size]);
            }
            pos += size;
        }
        None
    }

    #[test]
    fn avcc_record_is_built_from_annexb_nal_units() {
        let video = sample_video_avc();
        let record = build_avcc(&video.csd0, &video.csd1).unwrap();
        assert_eq!(record[0], 1);
        assert_eq!(record[1], 0x64);
        assert_eq!(record[2], 0x00);
        assert_eq!(record[3], 0x1f);
        assert_eq!(record[4], 0xff);
        assert_eq!(record[5], 0xe1);
        let sps_len = u16::from_be_bytes([record[6], record[7]]) as usize;
        assert_eq!(sps_len, 5);
        assert_eq!(&record[8..13], &[0x67, 0x64, 0x00, 0x1f, 0xac]);
        assert_eq!(record[13], 1);
        let pps_len = u16::from_be_bytes([record[14], record[15]]) as usize;
        assert_eq!(pps_len, 4);
        assert_eq!(&record[16..20], &[0x68, 0xee, 0x3c, 0x80]);
    }

    #[test]
    fn init_segment_puts_moov_before_media_and_lists_tracks() {
        let init = build_init_segment(&sample_video_hevc(), Some(&sample_audio())).unwrap();
        let boxes = top_level_boxes(&init);
        assert_eq!(boxes[0].0, *b"ftyp");
        assert_eq!(boxes[1].0, *b"moov");
        assert_eq!(boxes.len(), 2);

        let (_, moov_pos, moov_size) = boxes[1];
        let moov_payload = &init[moov_pos + 8..moov_pos + moov_size];
        let mut trak_count = 0;
        let mut trex_count = 0;
        let mut pos = 0usize;
        while pos + 8 <= moov_payload.len() {
            let size = u32::from_be_bytes(moov_payload[pos..pos + 4].try_into().unwrap()) as usize;
            let kind = &moov_payload[pos + 4..pos + 8];
            if kind == b"trak" {
                trak_count += 1;
            }
            if kind == b"mvex" {
                let mvex = &moov_payload[pos + 8..pos + size];
                let mut mpos = 0usize;
                while mpos + 8 <= mvex.len() {
                    let msize =
                        u32::from_be_bytes(mvex[mpos..mpos + 4].try_into().unwrap()) as usize;
                    if &mvex[mpos + 4..mpos + 8] == b"trex" {
                        trex_count += 1;
                    }
                    mpos += msize;
                }
            }
            pos += size;
        }
        assert_eq!(trak_count, 2);
        assert_eq!(trex_count, 2);

        let video_entry_boxes = find_child(moov_payload, b"trak").unwrap();
        assert!(!video_entry_boxes.is_empty());
    }

    #[test]
    fn video_fragments_preserve_vfr_decode_times_and_durations() {
        let mut writer = FragmentWriter::new(Vec::new(), &sample_video_hevc(), None).unwrap();
        let pts = [0i64, 8_333, 16_667, 25_000, 41_667];
        for (index, pts_us) in pts.iter().enumerate() {
            let duration = if index + 1 < pts.len() {
                (pts[index + 1] - pts_us) as u32
            } else {
                16_667
            };
            writer
                .write_video(*pts_us, duration, index == 0, &[index as u8; 16])
                .unwrap();
        }
        let data = writer.into_inner();
        let boxes = top_level_boxes(&data);
        assert_eq!(boxes[0].0, *b"ftyp");
        assert_eq!(boxes[1].0, *b"moov");
        let fragments: Vec<_> = boxes.iter().filter(|b| b.0 == *b"moof").collect();
        // Contiguous GOP frames batch into a single fragment.
        assert_eq!(fragments.len(), 1);

        let mut decoded_times = Vec::new();
        let mut durations = Vec::new();
        for (_, pos, _) in &fragments {
            let moof = &data[*pos..];
            let moof_size = u32::from_be_bytes(moof[0..4].try_into().unwrap()) as usize;
            let moof_payload = &moof[8..moof_size];
            let mut mpos = 0usize;
            let mut traf_payload: Option<&[u8]> = None;
            while mpos + 8 <= moof_payload.len() {
                let size =
                    u32::from_be_bytes(moof_payload[mpos..mpos + 4].try_into().unwrap()) as usize;
                if &moof_payload[mpos + 4..mpos + 8] == b"traf" {
                    traf_payload = Some(&moof_payload[mpos + 8..mpos + size]);
                }
                mpos += size;
            }
            let traf = traf_payload.unwrap();
            let mut tpos = 0usize;
            let mut tfdt_value = 0u64;
            while tpos + 8 <= traf.len() {
                let size = u32::from_be_bytes(traf[tpos..tpos + 4].try_into().unwrap()) as usize;
                let kind = &traf[tpos + 4..tpos + 8];
                let body = &traf[tpos + 8..tpos + size];
                if kind == b"tfdt" {
                    tfdt_value = u64::from_be_bytes(body[4..12].try_into().unwrap());
                } else if kind == b"trun" {
                    let count = u32::from_be_bytes(body[4..8].try_into().unwrap()) as usize;
                    let trun_offset = u32::from_be_bytes(body[8..12].try_into().unwrap());
                    assert_eq!(trun_offset as usize, moof_size + 8);
                    let mut cursor = tfdt_value;
                    for entry in 0..count {
                        let base = 12 + entry * 12;
                        let dur = u32::from_be_bytes(body[base..base + 4].try_into().unwrap());
                        decoded_times.push(cursor);
                        durations.push(dur);
                        cursor += dur as u64;
                    }
                }
                tpos += size;
            }
        }
        assert_eq!(decoded_times, vec![0, 8_333, 16_667, 25_000, 41_667]);
        assert_eq!(durations, vec![8_333, 8_334, 8_333, 16_667, 16_667]);
    }

    #[test]
    fn audio_fragments_convert_microseconds_to_sample_ticks() {
        let mut writer =
            FragmentWriter::new(Vec::new(), &sample_video_hevc(), Some(&sample_audio())).unwrap();
        writer
            .write_audio(1_000_000, AUDIO_FRAME_SAMPLES, &[7u8; 8])
            .unwrap();
        writer
            .write_audio(21_333, AUDIO_FRAME_SAMPLES, &[8u8; 8])
            .unwrap();
        let data = writer.into_inner();
        let boxes = top_level_boxes(&data);
        let moofs: Vec<_> = boxes.iter().filter(|b| b.0 == *b"moof").collect();
        assert_eq!(moofs.len(), 2);
        assert_eq!(boxes.iter().filter(|b| b.0 == *b"mdat").count(), 2);

        let mut ticks = Vec::new();
        let mut audio_durations = Vec::new();
        for (_, pos, _) in &moofs {
            let moof_size = u32::from_be_bytes(data[*pos..*pos + 4].try_into().unwrap()) as usize;
            let moof = &data[*pos..*pos + moof_size];
            let mut p = 8usize;
            while p + 8 <= moof.len() {
                let size = u32::from_be_bytes(moof[p..p + 4].try_into().unwrap()) as usize;
                if &moof[p + 4..p + 8] == b"traf" {
                    let traf = &moof[p + 8..p + size];
                    let mut q = 0usize;
                    while q + 8 <= traf.len() {
                        let s = u32::from_be_bytes(traf[q..q + 4].try_into().unwrap()) as usize;
                        let kind = &traf[q + 4..q + 8];
                        let body = &traf[q + 8..q + s];
                        if kind == b"tfdt" {
                            ticks.push(u64::from_be_bytes(body[4..12].try_into().unwrap()));
                        } else if kind == b"trun" {
                            audio_durations
                                .push(u32::from_be_bytes(body[12..16].try_into().unwrap()));
                        }
                        q += s;
                    }
                }
                p += size;
            }
        }
        assert_eq!(ticks, vec![48_000, 1_024]);
        assert_eq!(
            audio_durations,
            vec![AUDIO_FRAME_SAMPLES, AUDIO_FRAME_SAMPLES]
        );
    }

    #[test]
    fn rejects_unknown_codec_mime() {
        let mut video = sample_video_hevc();
        video.mime = "video/x-vnd.on2.vp9".into();
        let err = build_init_segment(&video, None).unwrap_err();
        assert!(matches!(err, MuxError::InvalidConfig(_)));
    }

    fn hevc_annexb_param_sets() -> Vec<u8> {
        // VPS (type 32), SPS (type 33) with a minimal profile_tier_level,
        // and PPS (type 34), each with a 4 byte Annex B start code.
        let mut data = Vec::new();
        for nal in [
            &[0x40u8, 0x01, 0x0c, 0x01, 0xff, 0xff, 0x01, 0x60][..],
            &[
                0x42, 0x01, 0x01, 0x01, 0x60, 0x00, 0x00, 0x03, 0x00, 0x90, 0x00, 0x00, 0x03, 0x00,
                0x00, 0x03, 0x00, 0x5d, 0xac, 0x59,
            ][..],
            &[0x44, 0x01, 0xc1, 0x72, 0xb4, 0x62, 0x40][..],
        ] {
            data.extend_from_slice(&[0, 0, 0, 1]);
            data.extend_from_slice(nal);
        }
        data
    }

    #[test]
    fn converts_hevc_annexb_csd_to_hvcc_record() {
        let mut video = sample_video_hevc();
        video.csd0 = hevc_annexb_param_sets();
        let normalized = normalize_video_config(&video).unwrap();
        assert!(is_hvcc_record(&normalized.csd0));
        assert!(normalized.csd1.is_empty());
        let hvcc = &normalized.csd0;
        assert_eq!(hvcc[0], 1);
        assert_eq!(hvcc[1], 0x01); // Main profile, tier 0
        assert_eq!(hvcc[12], 0x5d); // level_idc from SPS
        assert_eq!(hvcc[21] & 0x03, 0x03); // 4 byte NAL lengths
        assert_eq!(hvcc[22], 3); // VPS, SPS, PPS arrays
        assert_eq!(hvcc[23], 0x80 | 32);
        assert_eq!(u16::from_be_bytes([hvcc[24], hvcc[25]]), 1);
        let vps_len = u16::from_be_bytes([hvcc[26], hvcc[27]]) as usize;
        assert_eq!(
            &hvcc[28..28 + vps_len],
            &[0x40, 0x01, 0x0c, 0x01, 0xff, 0xff, 0x01, 0x60]
        );

        let init = build_init_segment(&video, None).unwrap();
        let boxes = top_level_boxes(&init);
        assert_eq!(boxes[0].0, *b"ftyp");
        assert_eq!(boxes[1].0, *b"moov");
        assert!(init.windows(4).any(|window| window == b"hvcC"));
    }

    #[test]
    fn converts_hevc_length_prefixed_csd_to_hvcc_record() {
        let mut video = sample_video_hevc();
        let mut csd0 = Vec::new();
        for nal in [
            &[0x40u8, 0x01, 0x0c, 0x01, 0xff, 0xff, 0x01, 0x60][..],
            &[
                0x42, 0x01, 0x01, 0x01, 0x60, 0x00, 0x00, 0x03, 0x00, 0x90, 0x00, 0x00, 0x03, 0x00,
                0x00, 0x03, 0x00, 0x5d, 0xac, 0x59,
            ][..],
        ] {
            csd0.extend_from_slice(&(nal.len() as u32).to_be_bytes());
            csd0.extend_from_slice(nal);
        }
        video.csd0 = csd0;
        video.csd1 = {
            let pps = [0x44u8, 0x01, 0xc1, 0x72, 0xb4, 0x62, 0x40];
            let mut chunk = Vec::from((pps.len() as u32).to_be_bytes());
            chunk.extend_from_slice(&pps);
            chunk
        };
        let normalized = normalize_video_config(&video).unwrap();
        assert!(is_hvcc_record(&normalized.csd0));
        assert_eq!(normalized.csd0[22], 3);
        assert!(normalized.csd1.is_empty());
    }

    #[test]
    fn rejects_hevc_annexb_csd_without_parameter_sets() {
        let mut video = sample_video_hevc();
        video.csd0 = vec![0, 0, 0, 1, 0x40, 0x01, 0x0c];
        let err = build_init_segment(&video, None).unwrap_err();
        assert!(matches!(err, MuxError::InvalidConfig(_)));
    }

    #[test]
    fn hevc_annexb_samples_become_length_prefixed() {
        let data = [
            0, 0, 0, 1, 0x26, 0x01, 0x11, 0x22, 0, 0, 1, 0x02, 0x01, 0x33,
        ];
        let normalized = normalize_video_sample(&data);
        assert_eq!(
            normalized.as_ref(),
            &[0, 0, 0, 4, 0x26, 0x01, 0x11, 0x22, 0, 0, 0, 3, 0x02, 0x01, 0x33]
        );
        let already = [0, 0, 0, 4, 0x26, 0x01, 0x11, 0x22];
        assert!(matches!(normalize_video_sample(&already), Cow::Borrowed(_)));
    }

    #[test]
    fn hevc_writer_normalizes_annexb_samples_in_fragment() {
        let mut video = sample_video_hevc();
        video.csd0 = hevc_annexb_param_sets();
        let mut writer = FragmentWriter::new(Vec::new(), &video, None).unwrap();
        let sample = [0, 0, 0, 1, 0x26, 0x01, 0xaa, 0xbb];
        writer.write_video(0, 16_667, true, &sample).unwrap();
        let data = writer.into_inner();
        let boxes = top_level_boxes(&data);
        let mdat = boxes.iter().find(|b| b.0 == *b"mdat").unwrap();
        let payload = &data[mdat.1 + 8..mdat.1 + mdat.2];
        assert_eq!(payload, &[0, 0, 0, 4, 0x26, 0x01, 0xaa, 0xbb]);
    }

    #[test]
    fn append_normalized_video_sample_matches_normalize_video_sample() {
        let cases: &[&[u8]] = &[
            &[0, 0, 0, 1, 0x65, 0x88, 0x84],
            &[0, 0, 1, 0x41, 0x9a, 0, 0, 0, 1, 0x68, 0xee],
            &[0, 0, 0, 4, 0x26, 0x01, 0x11, 0x22],
            &[0x61, 0xe0, 0x10],
        ];
        for case in cases {
            let expected = normalize_video_sample(case);
            let mut out = vec![0xaa, 0xbb];
            let written = append_normalized_video_sample(case, &mut out);
            assert_eq!(written, expected.len());
            assert_eq!(&out[2..], expected.as_ref());
        }
    }
}
