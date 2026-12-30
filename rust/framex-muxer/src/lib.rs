//! Fragmented MP4 writer for FrameX.
//!
//! The init segment (`ftyp` + `moov`) is written first so recordings start
//! playing without a trailing metadata scan. Every sample becomes its own
//! `moof` + `mdat` fragment, which keeps decode timestamps exact for variable
//! frame rate video and makes instant replay extraction trivial: a replay file
//! is the same header followed by the selected fragments.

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
    /// HEVC: hvcC record. H.264: SPS, Annex B or raw.
    pub csd0: Vec<u8>,
    /// H.264: PPS, Annex B or raw. Empty for HEVC.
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
    let codec = VideoCodec::from_mime(&video.mime)?;
    let child = match codec {
        VideoCodec::Hevc => {
            if video.csd0.len() < 23 {
                return Err(MuxError::InvalidConfig(
                    "HEVC csd-0 must be an hvcC record".into(),
                ));
            }
            if video.csd0.starts_with(&[0, 0, 0, 1]) || video.csd0.starts_with(&[0, 0, 1]) {
                return Err(MuxError::InvalidConfig(
                    "HEVC csd-0 is Annex B; expected hvcC".into(),
                ));
            }
            bbox(b"hvcC", &video.csd0)
        }
        VideoCodec::Avc => {
            let sps_list = split_annexb(&video.csd0);
            let sps = sps_list
                .first()
                .ok_or_else(|| MuxError::InvalidConfig("H.264 SPS missing".into()))?;
            let pps_owned: Vec<&[u8]>;
            let pps = if !video.csd1.is_empty() {
                pps_owned = split_annexb(&video.csd1);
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

fn build_fragment(
    sequence: u32,
    track_id: u32,
    decode_time: u64,
    duration: u32,
    sample_flags: Option<u32>,
    data: &[u8],
) -> Vec<u8> {
    let trun_flags: u32 = if sample_flags.is_some() {
        0x0000_0701 // data_offset | duration | size | sample_flags
    } else {
        0x0000_0301 // data_offset | duration | size
    };

    let build = |data_offset: u32| -> Vec<u8> {
        let mfhd = full_box(b"mfhd", 0, 0, &sequence.to_be_bytes());

        let tfhd = full_box(b"tfhd", 0, 0x0000_0200, &track_id.to_be_bytes());
        let mut tfdt_payload = Vec::with_capacity(8);
        push_u64(&mut tfdt_payload, decode_time);
        let tfdt = full_box(b"tfdt", 1, 0, &tfdt_payload);

        let mut trun_payload = Vec::with_capacity(24);
        push_u32(&mut trun_payload, 1); // sample_count
        push_u32(&mut trun_payload, data_offset);
        push_u32(&mut trun_payload, duration);
        push_u32(&mut trun_payload, data.len() as u32);
        if let Some(flags) = sample_flags {
            push_u32(&mut trun_payload, flags);
        }
        let trun = full_box(b"trun", 0, trun_flags, &trun_payload);

        let mut traf_payload = Vec::new();
        traf_payload.extend_from_slice(&tfhd);
        traf_payload.extend_from_slice(&tfdt);
        traf_payload.extend_from_slice(&trun);
        let traf = bbox(b"traf", &traf_payload);

        let mut moof_payload = Vec::with_capacity(mfhd.len() + traf.len());
        moof_payload.extend_from_slice(&mfhd);
        moof_payload.extend_from_slice(&traf);
        bbox(b"moof", &moof_payload)
    };

    let probe = build(0);
    let data_offset = (probe.len() + 8) as u32;
    let mut moof = build(data_offset);
    moof.reserve(8 + data.len());
    push_u32(&mut moof, (8 + data.len()) as u32);
    moof.extend_from_slice(b"mdat");
    moof.extend_from_slice(data);
    moof
}

/// Streaming fragmented MP4 writer. One fragment is emitted per sample.
pub struct FragmentWriter<W: Write> {
    writer: W,
    audio: bool,
    audio_timescale: u32,
    next_sequence: u32,
    bytes_written: u64,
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
        })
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
        let fragment = build_fragment(
            self.next_sequence,
            1,
            pts_us.max(0) as u64,
            duration_us.max(1),
            Some(if is_sync {
                SYNC_SAMPLE_FLAGS
            } else {
                NON_SYNC_SAMPLE_FLAGS
            }),
            data,
        );
        self.next_sequence = self.next_sequence.wrapping_add(1);
        self.writer.write_all(&fragment)?;
        self.bytes_written += fragment.len() as u64;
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
        let ticks = (base * self.audio_timescale as u128 + 500_000) / 1_000_000;
        let fragment = build_fragment(
            self.next_sequence,
            2,
            ticks as u64,
            sample_count.max(1),
            None,
            data,
        );
        self.next_sequence = self.next_sequence.wrapping_add(1);
        self.writer.write_all(&fragment)?;
        self.bytes_written += fragment.len() as u64;
        Ok(())
    }

    pub fn bytes_written(&self) -> u64 {
        self.bytes_written
    }

    pub fn flush(&mut self) -> Result<(), MuxError> {
        self.writer.flush()?;
        Ok(())
    }

    pub fn into_inner(self) -> W {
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
        assert_eq!(fragments.len(), pts.len());

        let mut decoded_times = Vec::new();
        let mut durations = Vec::new();
        for (idx, (_, pos, _)) in fragments.iter().enumerate() {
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
            let mut trun_duration = 0u32;
            let mut trun_offset = 0u32;
            while tpos + 8 <= traf.len() {
                let size = u32::from_be_bytes(traf[tpos..tpos + 4].try_into().unwrap()) as usize;
                let kind = &traf[tpos + 4..tpos + 8];
                let body = &traf[tpos + 8..tpos + size];
                if kind == b"tfdt" {
                    tfdt_value = u64::from_be_bytes(body[4..12].try_into().unwrap());
                } else if kind == b"trun" {
                    trun_offset = u32::from_be_bytes(body[8..12].try_into().unwrap());
                    trun_duration = u32::from_be_bytes(body[12..16].try_into().unwrap());
                }
                tpos += size;
            }
            assert_eq!(tfdt_value, pts[idx] as u64);
            durations.push(trun_duration);
            decoded_times.push(tfdt_value);
            assert_eq!(trun_offset as usize, moof_size + 8);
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

    #[test]
    fn rejects_hevc_annexb_csd() {
        let mut video = sample_video_hevc();
        video.csd0 = vec![0, 0, 0, 1, 0x40, 0x01, 0x0c];
        let err = build_init_segment(&video, None).unwrap_err();
        assert!(matches!(err, MuxError::InvalidConfig(_)));
    }
}
