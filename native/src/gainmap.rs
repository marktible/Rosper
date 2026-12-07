//! Read the JPEG XL jhgm bundle and ISO 21496-1 metadata used by Android Gainmap.
//! Positioned reads skip the main codestream without changing the decoder's cursor.
use serde::Serialize;
use std::{
    fs::File,
    io::{self, Read},
    os::unix::fs::FileExt,
};

#[derive(Serialize)]
pub struct Metadata {
    pub width: u32,
    pub height: u32,
    pub ratio_min: [f32; 3],
    pub ratio_max: [f32; 3],
    pub gamma: [f32; 3],
    pub epsilon_sdr: [f32; 3],
    pub epsilon_hdr: [f32; 3],
    pub display_min: f32,
    pub display_max: f32,
}

fn read<const N: usize>(r: &mut &[u8]) -> Option<[u8; N]> {
    let mut bytes = [0; N];
    r.read_exact(&mut bytes).ok()?;
    Some(bytes)
}
fn rational(r: &mut &[u8], signed: bool) -> Option<f32> {
    let bytes = read(r)?;
    let n = if signed {
        i32::from_be_bytes(bytes) as f64
    } else {
        u32::from_be_bytes(bytes) as f64
    };
    let d = u32::from_be_bytes(read(r)?);
    (d != 0).then(|| (n / d as f64) as f32)
}

pub fn bundle(file: &File) -> io::Result<Option<Vec<u8>>> {
    let end = file.metadata()?.len();
    let mut pos = 0;
    while end.saturating_sub(pos) >= 8 {
        let mut header = [0; 8];
        file.read_exact_at(&mut header, pos)?;
        let mut size = u32::from_be_bytes(header[..4].try_into().unwrap()) as u64;
        let mut header_len = 8;
        if size == 1 {
            if end.saturating_sub(pos) < 16 {
                break;
            }
            let mut large = [0; 8];
            file.read_exact_at(&mut large, pos + 8)?;
            size = u64::from_be_bytes(large);
            header_len = 16;
        } else if size == 0 {
            size = end - pos;
        }
        if size < header_len || size > end - pos {
            break;
        }
        if &header[4..] == b"jhgm" && size - header_len <= 32 * 1024 * 1024 {
            let mut bytes = vec![0; (size - header_len) as usize];
            file.read_exact_at(&mut bytes, pos + header_len)?;
            return Ok(Some(bytes));
        }
        pos += size;
    }
    Ok(None)
}

pub fn parse(mut data: &[u8]) -> Option<(Metadata, &[u8])> {
    if read::<1>(&mut data)?[0] != 0 {
        return None;
    }
    let len = u16::from_be_bytes(read(&mut data)?) as usize;
    let (mut meta, mut rest) = data.split_at_checked(len)?;
    if u16::from_be_bytes(read(&mut meta)?) != 0 {
        return None;
    }
    let _writer = read::<2>(&mut meta)?;
    let flags = read::<1>(&mut meta)?[0];
    let channels = if flags & 0x80 != 0 { 3 } else { 1 };
    let display_min = rational(&mut meta, false)?.exp2();
    let display_max = rational(&mut meta, false)?.exp2();
    if !display_min.is_finite()
        || display_min < 1.0
        || !display_max.is_finite()
        || display_max <= display_min
    {
        return None;
    }
    let mut m = Metadata {
        width: 0,
        height: 0,
        ratio_min: [0.; 3],
        ratio_max: [0.; 3],
        gamma: [0.; 3],
        epsilon_sdr: [0.; 3],
        epsilon_hdr: [0.; 3],
        display_min,
        display_max,
    };
    for c in 0..channels {
        m.ratio_min[c] = rational(&mut meta, true)?.exp2();
        m.ratio_max[c] = rational(&mut meta, true)?.exp2();
        m.gamma[c] = 1. / rational(&mut meta, false)?;
        m.epsilon_sdr[c] = rational(&mut meta, true)?;
        m.epsilon_hdr[c] = rational(&mut meta, true)?;
        if !m.ratio_min[c].is_finite()
            || !m.ratio_max[c].is_finite()
            || m.ratio_min[c] <= 0.
            || m.ratio_max[c] < m.ratio_min[c]
            || !m.gamma[c].is_finite()
            || m.gamma[c] <= 0.0
            || !m.epsilon_sdr[c].is_finite()
            || !m.epsilon_hdr[c].is_finite()
        {
            return None;
        }
    }
    if channels == 1 {
        for v in [
            &mut m.ratio_min,
            &mut m.ratio_max,
            &mut m.gamma,
            &mut m.epsilon_sdr,
            &mut m.epsilon_hdr,
        ] {
            let first = v[0];
            v.fill(first);
        }
    }
    let encoding_length = read::<1>(&mut rest)?[0] as usize;
    rest = rest.get(encoding_length..)?;
    let icc_length = u32::from_be_bytes(read(&mut rest)?) as usize;
    rest = rest.get(icc_length..)?;
    // Android 14/15 apply the gain in the base gamut. A bundle specifying
    // distinct alternative primaries needs a color-managed alternate rendition.
    if flags & 0x40 == 0 && (encoding_length > 0 || icc_length > 0) {
        return None;
    }
    Some((m, rest))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        io::Write,
        path::PathBuf,
        sync::atomic::{AtomicU64, Ordering},
    };

    struct TempFile {
        path: PathBuf,
        file: File,
    }

    impl TempFile {
        fn new(bytes: &[u8]) -> Self {
            static COUNTER: AtomicU64 = AtomicU64::new(0);
            let id = COUNTER.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir()
                .join(format!("rosper_gainmap_{}_{id}.bin", std::process::id()));
            let mut file = std::fs::OpenOptions::new()
                .create(true)
                .truncate(true)
                .read(true)
                .write(true)
                .open(&path)
                .unwrap();
            file.write_all(bytes).unwrap();
            file.flush().unwrap();
            Self { path, file }
        }
    }

    impl Drop for TempFile {
        fn drop(&mut self) {
            let _ = std::fs::remove_file(&self.path);
        }
    }

    #[derive(Clone, Copy)]
    struct ChannelSpec {
        ratio_min: (i32, u32),
        ratio_max: (i32, u32),
        gamma: (u32, u32),
        epsilon_sdr: (i32, u32),
        epsilon_hdr: (i32, u32),
    }

    impl Default for ChannelSpec {
        fn default() -> Self {
            Self {
                ratio_min: (0, 1),
                ratio_max: (2, 1),
                gamma: (1, 1),
                epsilon_sdr: (0, 1),
                epsilon_hdr: (0, 1),
            }
        }
    }

    fn push_u_rat(buf: &mut Vec<u8>, n: u32, d: u32) {
        buf.extend_from_slice(&n.to_be_bytes());
        buf.extend_from_slice(&d.to_be_bytes());
    }

    fn push_s_rat(buf: &mut Vec<u8>, n: i32, d: u32) {
        buf.extend_from_slice(&n.to_be_bytes());
        buf.extend_from_slice(&d.to_be_bytes());
    }

    fn make_bundle(
        flags: u8,
        display_min: (u32, u32),
        display_max: (u32, u32),
        channels: &[ChannelSpec],
        encoding: &[u8],
        icc: &[u8],
        codestream: &[u8],
    ) -> Vec<u8> {
        let mut meta = Vec::new();
        meta.extend_from_slice(&0u16.to_be_bytes()); // min version
        meta.extend_from_slice(&0u16.to_be_bytes()); // writer version
        meta.push(flags);
        push_u_rat(&mut meta, display_min.0, display_min.1);
        push_u_rat(&mut meta, display_max.0, display_max.1);
        for ch in channels {
            push_s_rat(&mut meta, ch.ratio_min.0, ch.ratio_min.1);
            push_s_rat(&mut meta, ch.ratio_max.0, ch.ratio_max.1);
            push_u_rat(&mut meta, ch.gamma.0, ch.gamma.1);
            push_s_rat(&mut meta, ch.epsilon_sdr.0, ch.epsilon_sdr.1);
            push_s_rat(&mut meta, ch.epsilon_hdr.0, ch.epsilon_hdr.1);
        }

        let mut out = Vec::new();
        out.push(0); // jhgm version
        out.extend_from_slice(&(meta.len() as u16).to_be_bytes());
        out.extend_from_slice(&meta);
        out.push(encoding.len() as u8);
        out.extend_from_slice(encoding);
        out.extend_from_slice(&(icc.len() as u32).to_be_bytes());
        out.extend_from_slice(icc);
        out.extend_from_slice(codestream);
        out
    }

    #[test]
    fn bundle_handles_truncated_size_1_boxes_and_64bit_boxes() {
        // 8-byte header with size == 1 and no 64-bit size payload.
        let truncated_8 = TempFile::new(&[0, 0, 0, 1, b'j', b'h', b'g', b'm']);
        assert_eq!(bundle(&truncated_8.file).unwrap(), None);

        // 12-byte file with size == 1 (fewer than 16 bytes available).
        let truncated_12 = TempFile::new(&[0, 0, 0, 1, b'f', b'r', b'e', b'e', 0, 0, 0, 24]);
        assert_eq!(bundle(&truncated_12.file).unwrap(), None);

        // 16-byte box with size == 1 and invalid largesize < 16 or == 0.
        let mut small_large = Vec::new();
        small_large.extend_from_slice(&1u32.to_be_bytes());
        small_large.extend_from_slice(b"free");
        small_large.extend_from_slice(&8u64.to_be_bytes());
        let small_large_file = TempFile::new(&small_large);
        assert_eq!(bundle(&small_large_file.file).unwrap(), None);

        let mut zero_large = Vec::new();
        zero_large.extend_from_slice(&1u32.to_be_bytes());
        zero_large.extend_from_slice(b"free");
        zero_large.extend_from_slice(&0u64.to_be_bytes());
        zero_large.extend_from_slice(&[0u8; 8]);
        let zero_large_file = TempFile::new(&zero_large);
        assert_eq!(bundle(&zero_large_file.file).unwrap(), None);

        // Valid 64-bit free box followed by a valid 64-bit jhgm box.
        let mut valid = Vec::new();
        valid.extend_from_slice(&1u32.to_be_bytes());
        valid.extend_from_slice(b"free");
        valid.extend_from_slice(&20u64.to_be_bytes());
        valid.extend_from_slice(b"pad!");
        let payload = b"gainmap-payload";
        valid.extend_from_slice(&1u32.to_be_bytes());
        valid.extend_from_slice(b"jhgm");
        valid.extend_from_slice(&((16 + payload.len()) as u64).to_be_bytes());
        valid.extend_from_slice(payload);
        let valid_file = TempFile::new(&valid);
        assert_eq!(bundle(&valid_file.file).unwrap().as_deref(), Some(payload.as_slice()));
    }

    #[test]
    fn parse_single_and_multi_channel_metadata() {
        let single_bytes = make_bundle(
            0x40,
            (0, 1),
            (2, 1),
            &[ChannelSpec {
                ratio_min: (-1, 1),
                ratio_max: (3, 1),
                gamma: (1, 2),
                epsilon_sdr: (1, 100),
                epsilon_hdr: (-1, 50),
            }],
            b"",
            b"",
            b"codestream",
        );
        let (single, rest) = parse(&single_bytes).unwrap();
        assert_eq!(rest, b"codestream");
        assert_eq!(single.display_min, 1.0);
        assert_eq!(single.display_max, 4.0);
        assert_eq!(single.ratio_min, [0.5; 3]);
        assert_eq!(single.ratio_max, [8.0; 3]);
        assert_eq!(single.gamma, [2.0; 3]);
        assert_eq!(single.epsilon_sdr, [0.01; 3]);
        assert_eq!(single.epsilon_hdr, [-0.02; 3]);

        let multi_bytes = make_bundle(
            0x80,
            (1, 1),
            (3, 1),
            &[
                ChannelSpec {
                    ratio_min: (0, 1),
                    ratio_max: (1, 1),
                    gamma: (1, 1),
                    epsilon_sdr: (1, 10),
                    epsilon_hdr: (1, 20),
                },
                ChannelSpec {
                    ratio_min: (1, 1),
                    ratio_max: (2, 1),
                    gamma: (2, 1),
                    epsilon_sdr: (2, 10),
                    epsilon_hdr: (2, 20),
                },
                ChannelSpec {
                    ratio_min: (-1, 1),
                    ratio_max: (3, 1),
                    gamma: (1, 2),
                    epsilon_sdr: (3, 10),
                    epsilon_hdr: (3, 20),
                },
            ],
            b"",
            b"",
            b"rgb-codestream",
        );
        let (multi, rest) = parse(&multi_bytes).unwrap();
        assert_eq!(rest, b"rgb-codestream");
        assert_eq!(multi.display_min, 2.0);
        assert_eq!(multi.display_max, 8.0);
        assert_eq!(multi.ratio_min, [1.0, 2.0, 0.5]);
        assert_eq!(multi.ratio_max, [2.0, 4.0, 8.0]);
        assert_eq!(multi.gamma, [1.0, 0.5, 2.0]);
        assert_eq!(multi.epsilon_sdr, [0.1, 0.2, 0.3]);
        assert_eq!(multi.epsilon_hdr, [0.05, 0.1, 0.15]);
    }

    #[test]
    fn parse_rejects_zero_denominators() {
        let base = [ChannelSpec::default()];
        assert!(parse(&make_bundle(0x40, (0, 0), (2, 1), &base, b"", b"", b"")).is_none());
        assert!(parse(&make_bundle(0x40, (0, 1), (2, 0), &base, b"", b"", b"")).is_none());

        let bad_channels = [
            ChannelSpec { ratio_min: (0, 0), ..ChannelSpec::default() },
            ChannelSpec { ratio_max: (2, 0), ..ChannelSpec::default() },
            ChannelSpec { gamma: (1, 0), ..ChannelSpec::default() },
            ChannelSpec { epsilon_sdr: (0, 0), ..ChannelSpec::default() },
            ChannelSpec { epsilon_hdr: (0, 0), ..ChannelSpec::default() },
        ];
        for ch in bad_channels {
            assert!(parse(&make_bundle(0x40, (0, 1), (2, 1), &[ch], b"", b"", b"")).is_none());
        }
    }

    #[test]
    fn parse_rejects_invalid_gamma_and_headroom() {
        let base = [ChannelSpec::default()];
        // display_max <= display_min
        assert!(parse(&make_bundle(0x40, (2, 1), (2, 1), &base, b"", b"", b"")).is_none());
        assert!(parse(&make_bundle(0x40, (3, 1), (2, 1), &base, b"", b"", b"")).is_none());
        // Overflowing display_min / display_max (2^128 -> inf in f32)
        assert!(parse(&make_bundle(0x40, (128, 1), (200, 1), &base, b"", b"", b"")).is_none());
        assert!(parse(&make_bundle(0x40, (0, 1), (128, 1), &base, b"", b"", b"")).is_none());

        // Zero gamma numerator -> infinite 1 / gamma
        let zero_gamma = [ChannelSpec {
            gamma: (0, 1),
            ..ChannelSpec::default()
        }];
        assert!(parse(&make_bundle(0x40, (0, 1), (2, 1), &zero_gamma, b"", b"", b"")).is_none());

        // ratio_max < ratio_min
        let inverted_ratio = [ChannelSpec {
            ratio_min: (2, 1),
            ratio_max: (1, 1),
            ..ChannelSpec::default()
        }];
        assert!(
            parse(&make_bundle(0x40, (0, 1), (2, 1), &inverted_ratio, b"", b"", b"")).is_none()
        );

        // Overflowing ratio_min / ratio_max (2^128 -> inf in f32)
        let inf_ratio_min = [ChannelSpec {
            ratio_min: (128, 1),
            ratio_max: (129, 1),
            ..ChannelSpec::default()
        }];
        assert!(parse(&make_bundle(0x40, (0, 1), (2, 1), &inf_ratio_min, b"", b"", b"")).is_none());
        let inf_ratio_max = [ChannelSpec {
            ratio_max: (128, 1),
            ..ChannelSpec::default()
        }];
        assert!(parse(&make_bundle(0x40, (0, 1), (2, 1), &inf_ratio_max, b"", b"", b"")).is_none());
    }

    #[test]
    fn parse_rejects_alternate_color_space_without_base_flag() {
        let base = [ChannelSpec::default()];
        // Alternate color encoding present without 0x40 (use base color space).
        assert!(parse(&make_bundle(0x00, (0, 1), (2, 1), &base, &[1, 2], b"", b"")).is_none());
        // Alternate ICC profile present without 0x40.
        assert!(parse(&make_bundle(0x00, (0, 1), (2, 1), &base, b"", b"icc!", b"")).is_none());
        // Allowed when 0x40 (use base color space) is set.
        assert!(parse(&make_bundle(0x40, (0, 1), (2, 1), &base, &[1, 2], b"icc!", b"x")).is_some());
    }
}
