use crate::decoder::Result;
use image::{ColorType, codecs::jpeg::JpegEncoder};
use std::{
    fs::{self, File},
    io::{BufReader, BufWriter, Write},
    path::{Path, PathBuf},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
        mpsc,
    },
    thread,
};

const MAX_PNG_PIXELS: u64 = 250_000_000;

pub(crate) fn strip_encoder_threads() -> usize {
    std::thread::available_parallelism().map_or(2, |n| (n.get() / 2).clamp(2, 4))
}

#[cfg(target_os = "android")]
unsafe extern "C" {
    fn setpriority(which: i32, who: u32, prio: i32) -> i32;
}

#[inline]
pub(crate) fn set_strip_thread_priority() {
    #[cfg(target_os = "android")]
    unsafe {
        let _ = setpriority(0, 0, 4);
    }
}

#[inline(always)]
fn premul_u8(c: u8, a: u8) -> u8 {
    let t = c as u32 * a as u32 + 127;
    ((t + 1 + (t >> 8)) >> 8) as u8
}

struct StripJob {
    idx: u32,
    w: u32,
    h: u32,
    rgba: Vec<u8>,
    has_alpha: bool,
    opaque: bool,
}

pub(crate) fn encode_rgba_strip(
    out_dir: &Path,
    idx: u32,
    w: u32,
    h: u32,
    rgba: Vec<u8>,
    has_alpha: bool,
    opaque: bool,
) -> Result<()> {
    let tmp_path = out_dir.join(format!("s{idx}.tmp"));
    if opaque {
        let final_path = out_dir.join(format!("s{idx}.jpg"));
        let rgb = if has_alpha {
            let mut buf = vec![0u8; w as usize * h as usize * 3];
            for (dst, px) in buf.chunks_exact_mut(3).zip(rgba.chunks_exact(4)) {
                dst[0] = px[0];
                dst[1] = px[1];
                dst[2] = px[2];
            }
            buf
        } else {
            rgba
        };
        {
            let file = File::create(&tmp_path)?;
            let mut writer = BufWriter::with_capacity(64 * 1024, file);
            let mut enc = JpegEncoder::new_with_quality(&mut writer, 90);
            enc.encode(&rgb, w, h, ColorType::Rgb8.into())?;
            writer.flush()?;
        }
        fs::rename(&tmp_path, &final_path)?;
    } else {
        let final_path = out_dir.join(format!("s{idx}.r8"));
        let mut premul = rgba;
        for px in premul.chunks_exact_mut(4) {
            let a = px[3];
            if a == 255 {
                continue;
            }
            if a == 0 {
                px[0] = 0;
                px[1] = 0;
                px[2] = 0;
            } else {
                px[0] = premul_u8(px[0], a);
                px[1] = premul_u8(px[1], a);
                px[2] = premul_u8(px[2], a);
            }
        }
        {
            let file = File::create(&tmp_path)?;
            let mut writer = BufWriter::with_capacity(64 * 1024, file);
            writer.write_all(&w.to_le_bytes())?;
            writer.write_all(&h.to_le_bytes())?;
            writer.write_all(&premul)?;
            writer.flush()?;
        }
        fs::rename(&tmp_path, &final_path)?;
    }
    Ok(())
}

pub(crate) fn write_strip_meta(
    out_dir: &Path,
    w: u32,
    h: u32,
    strip_h: u32,
    count: u32,
) -> Result<()> {
    let meta_tmp = out_dir.join("meta.tmp");
    let meta_path: PathBuf = out_dir.join("meta.txt");
    {
        let mut f = File::create(&meta_tmp)?;
        writeln!(f, "{w} {h} {strip_h} {count}")?;
        f.flush()?;
    }
    fs::rename(&meta_tmp, &meta_path)?;
    Ok(())
}

fn encode_strip(out_dir: &Path, job: StripJob) -> Result<()> {
    encode_rgba_strip(
        out_dir,
        job.idx,
        job.w,
        job.h,
        job.rgba,
        job.has_alpha,
        job.opaque,
    )
}

/// Streams a PNG file in a single forward pass into random-access strip files (`s{i}.jpg` for
/// opaque strips, `s{i}.r8` premultiplied RGBA8 for translucent strips) plus `meta.txt`.
pub fn build_png_strips(file: File, out_dir: &Path, strip_height: u32) -> Result<(u32, u32, u32)> {
    fs::create_dir_all(out_dir)?;
    let strip_h = strip_height.clamp(256, 4096);
    let mut decoder = png::Decoder::new_with_limits(
        BufReader::with_capacity(256 * 1024, file),
        png::Limits {
            bytes: 256 * 1024 * 1024,
        },
    );
    decoder.set_transformations(png::Transformations::EXPAND | png::Transformations::STRIP_16);
    let mut reader = decoder.read_info()?;
    let info = reader.info();
    let w = info.width;
    let h = info.height;
    let ct = info.color_type;
    if w == 0 || h == 0 || (w as u64) * (h as u64) > MAX_PNG_PIXELS {
        return Err("PNG dimensions exceed strip cache budget".into());
    }
    let has_alpha = matches!(ct, png::ColorType::Rgba | png::ColorType::GrayscaleAlpha);
    let is_gray = matches!(ct, png::ColorType::Grayscale | png::ColorType::GrayscaleAlpha);
    let out_bpp = if has_alpha { 4usize } else { 3usize };
    let row_out_bytes = w as usize * out_bpp;

    // Bounded channel overlaps PNG inflate with strip encoding while keeping peak RAM <= ~30 MiB.
    let (tx, rx) = mpsc::sync_channel::<StripJob>(2);
    let shared_rx = Arc::new(std::sync::Mutex::new(rx));
    let failed = Arc::new(AtomicBool::new(false));
    let encoder_threads = strip_encoder_threads();
    let mut handles = Vec::with_capacity(encoder_threads);
    for worker_idx in 0..encoder_threads {
        let rx = Arc::clone(&shared_rx);
        let dir = out_dir.to_path_buf();
        let failed_flag = Arc::clone(&failed);
        let handle = thread::Builder::new()
            .name(format!("rosper-png-strip-{worker_idx}"))
            .spawn(move || -> Result<()> {
                set_strip_thread_priority();
                loop {
                    let job = {
                        let guard = rx.lock().unwrap_or_else(|e| e.into_inner());
                        match guard.recv() {
                            Ok(j) => j,
                            Err(_) => return Ok(()),
                        }
                    };
                    if failed_flag.load(Ordering::Relaxed) {
                        continue;
                    }
                    if let Err(err) = encode_strip(&dir, job) {
                        failed_flag.store(true, Ordering::Relaxed);
                        return Err(err);
                    }
                }
            })?;
        handles.push(handle);
    }

    let mut strip_idx: u32 = 0;
    let mut y: u32 = 0;
    let mut cur_buf: Vec<u8> = Vec::with_capacity(strip_h.min(h) as usize * row_out_bytes);
    let mut cur_rows: u32 = 0;
    let mut cur_opaque = true;

    let read_res: Result<()> = (|| {
        while y < h {
            let Some(row) = reader.next_row()? else {
                break;
            };
            let data = row.data();
            if is_gray {
                if has_alpha {
                    for px in data.chunks_exact(2) {
                        let g = px[0];
                        let a = px[1];
                        if a != 255 {
                            cur_opaque = false;
                        }
                        cur_buf.extend_from_slice(&[g, g, g, a]);
                    }
                } else {
                    for &g in data {
                        cur_buf.extend_from_slice(&[g, g, g]);
                    }
                }
            } else if has_alpha {
                if data.len() < row_out_bytes {
                    return Err("Truncated RGBA PNG row".into());
                }
                let slice = &data[..row_out_bytes];
                if cur_opaque {
                    for px in slice.chunks_exact(4) {
                        if px[3] != 255 {
                            cur_opaque = false;
                            break;
                        }
                    }
                }
                cur_buf.extend_from_slice(slice);
            } else {
                if data.len() < row_out_bytes {
                    return Err("Truncated RGB PNG row".into());
                }
                cur_buf.extend_from_slice(&data[..row_out_bytes]);
            }
            cur_rows += 1;
            y += 1;

            if cur_rows == strip_h || y == h {
                if failed.load(Ordering::Relaxed) {
                    return Err("PNG strip encoder failed".into());
                }
                let next_cap = strip_h.min(h.saturating_sub(y)) as usize * row_out_bytes;
                let filled = std::mem::replace(&mut cur_buf, Vec::with_capacity(next_cap));
                tx.send(StripJob {
                    idx: strip_idx,
                    w,
                    h: cur_rows,
                    rgba: filled,
                    has_alpha,
                    opaque: cur_opaque,
                })
                .map_err(|_| "PNG strip encoder channel closed")?;
                strip_idx += 1;
                cur_rows = 0;
                cur_opaque = true;
            }
        }
        Ok(())
    })();

    drop(tx);
    let mut first_err = read_res.err();
    for hnd in handles {
        match hnd.join() {
            Ok(Ok(())) => {}
            Ok(Err(e)) => {
                if first_err.is_none() {
                    first_err = Some(e);
                }
            }
            Err(_) => {
                if first_err.is_none() {
                    first_err = Some("PNG strip encoder panicked".into());
                }
            }
        }
    }
    if let Some(err) = first_err {
        return Err(err);
    }

    write_strip_meta(out_dir, w, h, strip_h, strip_idx)?;
    Ok((w, h, strip_idx))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_dir(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("rosper_png_strips_{tag}_{nanos}"));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn write_test_png(path: &Path, w: u32, h: u32, color_type: png::ColorType, pixels: &[u8]) {
        let file = File::create(path).unwrap();
        let mut enc = png::Encoder::new(BufWriter::new(file), w, h);
        enc.set_color(color_type);
        enc.set_depth(png::BitDepth::Eight);
        let mut writer = enc.write_header().unwrap();
        writer.write_image_data(pixels).unwrap();
    }

    #[test]
    fn builds_jpeg_strips_for_opaque_rgba_png() {
        let dir = temp_dir("opaque");
        let png_path = dir.join("in.png");
        let strips_dir = dir.join("strips");
        let (w, h) = (64u32, 600u32);
        let mut px = vec![255u8; (w * h * 4) as usize];
        for y in 0..h {
            for x in 0..w {
                let off = ((y * w + x) * 4) as usize;
                px[off] = (x * 4) as u8;
                px[off + 1] = (y % 256) as u8;
                px[off + 2] = 128;
                px[off + 3] = 255;
            }
        }
        write_test_png(&png_path, w, h, png::ColorType::Rgba, &px);
        let (out_w, out_h, count) =
            build_png_strips(File::open(&png_path).unwrap(), &strips_dir, 256).unwrap();
        assert_eq!((out_w, out_h, count), (w, h, 3));
        assert!(strips_dir.join("meta.txt").is_file());
        assert_eq!(
            fs::read_to_string(strips_dir.join("meta.txt")).unwrap().trim(),
            "64 600 256 3"
        );
        for i in 0..3 {
            assert!(strips_dir.join(format!("s{i}.jpg")).is_file());
        }
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn builds_premul_r8_strips_for_translucent_rgba_png() {
        let dir = temp_dir("alpha");
        let png_path = dir.join("in.png");
        let strips_dir = dir.join("strips");
        let (w, h) = (16u32, 300u32);
        let mut px = vec![0u8; (w * h * 4) as usize];
        for y in 0..h {
            for x in 0..w {
                let off = ((y * w + x) * 4) as usize;
                // First strip translucent (alpha=128), second strip opaque (alpha=255).
                if y < 256 {
                    px[off] = 200;
                    px[off + 1] = 100;
                    px[off + 2] = 50;
                    px[off + 3] = 128;
                } else {
                    px[off] = 40;
                    px[off + 1] = 80;
                    px[off + 2] = 120;
                    px[off + 3] = 255;
                }
            }
        }
        write_test_png(&png_path, w, h, png::ColorType::Rgba, &px);
        let (out_w, out_h, count) =
            build_png_strips(File::open(&png_path).unwrap(), &strips_dir, 256).unwrap();
        assert_eq!((out_w, out_h, count), (w, h, 2));
        let r8 = fs::read(strips_dir.join("s0.r8")).unwrap();
        assert_eq!(u32::from_le_bytes(r8[0..4].try_into().unwrap()), w);
        assert_eq!(u32::from_le_bytes(r8[4..8].try_into().unwrap()), 256);
        assert_eq!(r8.len(), 8 + (w * 256 * 4) as usize);
        assert_eq!(r8[8], premul_u8(200, 128));
        assert_eq!(r8[9], premul_u8(100, 128));
        assert_eq!(r8[10], premul_u8(50, 128));
        assert_eq!(r8[11], 128);
        assert!(strips_dir.join("s1.jpg").is_file());
        let _ = fs::remove_dir_all(&dir);
    }
}
