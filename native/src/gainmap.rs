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
            let mut large = [0; 8];
            file.read_exact_at(&mut large, pos + 8)?;
            size = u64::from_be_bytes(large);
            header_len = 16;
        }
        if size == 0 {
            size = end - pos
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
    if !display_max.is_finite() || display_max <= display_min {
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
        if !m.ratio_max[c].is_finite()
            || m.ratio_min[c] <= 0.
            || m.ratio_max[c] < m.ratio_min[c]
            || !m.gamma[c].is_finite()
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
