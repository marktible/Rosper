use half::f16;
use image::{DynamicImage, ImageDecoder, ImageFormat, ImageReader, imageops::FilterType};
use jxl_oxide::{
    AllocTracker, AuxBoxData, EnumColourEncoding as Encoding, HdrType, InitializeResult,
    JpegReconstructionStatus, JxlImage, JxlThreadPool, RenderingIntent,
};
use serde::Serialize;
use std::{
    fs::File,
    io::{BufRead, BufReader, Cursor, Read, Write},
    sync::{Mutex, OnceLock},
};

pub type Result<T> = std::result::Result<T, Box<dyn std::error::Error + Send + Sync>>;
const MIB: usize = 1024 * 1024;
const BASE_JXL_BUDGET_MIB: usize = 384;
const MAX_JXL_BUDGET_MIB: usize = 768;
static POOL: OnceLock<JxlThreadPool> = OnceLock::new();
static BUDGET: OnceLock<AllocTracker> = OnceLock::new();

// Keep the cap shared across viewer and background decoders. A small compressed
// lossless image can require several full-resolution sample buffers even for a tile.
fn jxl_budget_mib(total_memory: u64, low_ram: bool, is_64_bit: bool) -> usize {
    if low_ram || !is_64_bit {
        return BASE_JXL_BUDGET_MIB;
    }
    (total_memory / (4 * MIB as u64)).clamp(
        BASE_JXL_BUDGET_MIB as u64,
        MAX_JXL_BUDGET_MIB as u64,
    ) as usize
}

pub(crate) fn configure_jxl_budget(total_memory: u64, low_ram: bool) {
    BUDGET.get_or_init(|| {
        let mib = jxl_budget_mib(total_memory, low_ram, cfg!(target_pointer_width = "64"));
        AllocTracker::with_limit(mib * MIB)
    });
}

fn jxl_budget() -> &'static AllocTracker {
    // Android configures the tracker before opening the first native session.
    // Keep a conservative fallback there; allow the larger cap in host tests.
    BUDGET.get_or_init(|| {
        let mib = if cfg!(all(not(target_os = "android"), target_pointer_width = "64")) {
            MAX_JXL_BUDGET_MIB
        } else {
            BASE_JXL_BUDGET_MIB
        };
        AllocTracker::with_limit(mib * MIB)
    })
}

#[derive(Serialize)]
pub struct Info {
    pub width: u32,
    pub height: u32,
    pub output_width: u32,
    pub output_height: u32,
    pub space: &'static str,
    pub half_float: bool,
    pub frames: usize,
    pub loops: u32,
    pub reconstruct: bool,
    pub channels: Vec<String>,
    pub gainmap: Option<crate::gainmap::Metadata>,
    pub details: Vec<(String, String)>,
}

enum Source {
    Jxl(Box<Mutex<JxlImage>>, Option<Box<jxl_oxide::Render>>),
    Pixels(image::RgbaImage),
}
pub struct Photo {
    source: Source,
    pub(crate) gainmap: Option<Box<Photo>>,
    pub info: Info,
}

fn size(w: u32, h: u32, edge: u32) -> (u32, u32) {
    let longest = w.max(h);
    let edge = edge.clamp(1, 8192).min(longest) as u64;
    let scale = |n: u32| ((n as u64 * edge + longest as u64 / 2) / longest as u64).max(1) as u32;
    (scale(w), scale(h))
}

fn read_jxl(mut input: impl Read, preview: bool, first_frame: bool) -> Result<JxlImage> {
    let pool = POOL.get_or_init(|| {
        JxlThreadPool::rayon(Some(
            std::thread::available_parallelism()
                .map_or(2, |n| n.get())
                .min(4),
        ))
    });
    let budget = jxl_budget();
    let mut decoder = JxlImage::builder()
        .pool(pool.clone())
        .alloc_tracker(budget.clone())
        .build_uninit();
    // Container headers may straddle reads. Keep the unconsumed suffix when
    // extending the buffer, including after the final codestream frame.
    let mut chunk = [0u8; 65536];
    let mut kept = 0;
    let mut total = 0;
    let mut image = loop {
        let n = input.read(&mut chunk[kept..])?;
        if n == 0 {
            return Err("Incomplete JPEG XL header".into());
        }
        total += n;
        if total > 256 * MIB {
            return Err("File exceeds the decoder input budget".into());
        }
        let used = decoder.feed_bytes(&chunk[..kept + n])?;
        chunk.copy_within(used..kept + n, 0);
        kept = kept + n - used;
        match decoder.try_init()? {
            InitializeResult::NeedMoreData(next) => decoder = next,
            InitializeResult::Initialized(image) => break image,
        }
    };
    if image.width() as u64 * image.height() as u64 > 160_000_000 {
        return Err("Image exceeds the decoder pixel budget".into());
    }
    loop {
        if first_frame
            && image.num_loaded_keyframes() > 0
            && (image.image_header().metadata.animation.is_some()
                || image.jpeg_reconstruction_status() != JpegReconstructionStatus::NeedMoreData)
        {
            return Ok(image);
        }
        let n = input.read(&mut chunk[kept..])?;
        if n == 0 && kept == 0 {
            break;
        }
        total += n;
        if total > 256 * MIB {
            return Err("File exceeds the decoder input budget".into());
        }
        let used = image.feed_bytes(&chunk[..kept + n])?;
        if used == 0 && (n == 0 || n + kept == chunk.len()) {
            return Err("Incomplete JPEG XL container".into());
        }
        chunk.copy_within(used..kept + n, 0);
        kept = kept + n - used;
    }
    if !preview {
        image.finalize()?;
        if !image.is_loading_done() || image.num_loaded_keyframes() == 0 {
            return Err("Incomplete JPEG XL image".into());
        }
    }
    Ok(image)
}

fn embedded_jpeg_thumbnail(image: &JxlImage) -> Option<Vec<u8>> {
    let AuxBoxData::Data(raw) = image.aux_boxes().first_exif().ok()? else {
        return None;
    };
    let tiff = raw.payload().get(raw.tiff_header_offset() as usize..)?;
    if tiff.len() > 2 * MIB {
        return None;
    }
    let exif = exif::Reader::new().read_raw(tiff.to_vec()).ok()?;
    let tag = |name| exif.get_field(name, exif::In::THUMBNAIL)?.value.get_uint(0);
    if tag(exif::Tag::Orientation).unwrap_or(1) != 1 {
        return None;
    }
    let start = tag(exif::Tag::JPEGInterchangeFormat)? as usize;
    let length = tag(exif::Tag::JPEGInterchangeFormatLength)? as usize;
    let bytes = tiff.get(start..start.checked_add(length)?)?;
    bytes
        .starts_with(&[0xff, 0xd8, 0xff])
        .then(|| bytes.to_vec())
}

impl Photo {
    pub fn open(file: File, name: &str, edge: u32, display: i32) -> Result<Self> {
        let mut input = BufReader::new(file);
        let signature = input.fill_buf()?;
        if signature.starts_with(&[0xff, 0x0a])
            || signature.starts_with(b"\0\0\0\x0cJXL \r\n\x87\n")
        {
            let preview = display == -1;
            let limit = if preview { 128 * 1024 } else { 256 * MIB + 1 };
            let bundle = if display == 2 && signature.starts_with(b"\0\0\0\x0c") {
                crate::gainmap::bundle(input.get_ref()).ok().flatten()
            } else {
                None
            };
            let image = read_jxl(input.take(limit as u64), preview, display == -2)?;
            let mut photo = Self::jxl(image, edge, display)?;
            if let Some((mut metadata, data)) = bundle.as_deref().and_then(crate::gainmap::parse)
                && let Ok(map) =
                    read_jxl(data, false, false).and_then(|image| Self::jxl(image, edge, 4))
            {
                metadata.width = map.info.output_width;
                metadata.height = map.info.output_height;
                photo.info.gainmap = Some(metadata);
                photo.gainmap = Some(Box::new(map));
                photo
                    .info
                    .details
                    .push(("HDR".into(), "ISO 21496-1 gain map".into()));
            }
            return Ok(photo);
        }
        let mut bytes = Vec::new();
        input.take((256 * MIB + 1) as u64).read_to_end(&mut bytes)?;
        if bytes.len() > 256 * MIB {
            return Err("File exceeds the decoder input budget".into());
        }
        let (mut image, format) = if bytes.starts_with(b"\0\0\0\x0cjP  \r\n\x87\n")
            || bytes.starts_with(&[0xff, 0x4f, 0xff, 0x51])
        {
            let decoder = hayro_jpeg2000::Image::new(&bytes, &Default::default())
                .map_err(|e| format!("JPEG 2000: {e:?}"))?;
            if decoder.width() as u64 * decoder.height() as u64 > 64_000_000 {
                return Err("JPEG 2000 exceeds pixel budget".into());
            }
            (DynamicImage::from_decoder(decoder)?, "JPEG 2000".to_owned())
        } else {
            let format = image::guess_format(&bytes)
                .ok()
                .or_else(|| ImageFormat::from_path(name).ok())
                .ok_or("Unknown image format")?;
            let mut reader = ImageReader::with_format(Cursor::new(bytes), format);
            let mut limits = image::Limits::default();
            limits.max_alloc = Some((256 * MIB) as u64);
            reader.limits(limits);
            let mut decoder = reader.into_decoder()?;
            let orientation = decoder.orientation()?;
            let mut image = DynamicImage::from_decoder(decoder)?;
            image.apply_orientation(orientation);
            (image, format!("{format:?}"))
        };
        let (width, height) = (image.width(), image.height());
        let (output_width, output_height) = size(width, height, edge);
        if (width, height) != (output_width, output_height) {
            image = image.resize_exact(output_width, output_height, FilterType::Triangle);
        }
        Ok(Self {
            gainmap: None,
            source: Source::Pixels(image.into_rgba8()),
            info: Info {
                width,
                height,
                output_width,
                output_height,
                space: "SRGB",
                half_float: false,
                frames: 1,
                loops: 1,
                reconstruct: false,
                channels: Vec::new(),
                gainmap: None,
                details: vec![("Decoder".into(), format!("{format} · Rust"))],
            },
        })
    }

    fn jxl(mut image: JxlImage, edge: u32, display: i32) -> Result<Self> {
        let hdr = image.hdr_type();
        let intent = RenderingIntent::Relative;
        let meta = &image.image_header().metadata;
        let native_srgb = meta.colour_encoding.is_srgb();
        let (space, encoding) = match (display, hdr) {
            (2, Some(HdrType::Pq)) => ("BT2020_PQ", Encoding::bt2100_pq(intent)),
            (2, Some(HdrType::Hlg)) => ("BT2020_HLG", Encoding::bt2100_hlg(intent)),
            (1 | 2, _) if !native_srgb => ("DISPLAY_P3", Encoding::display_p3(intent)),
            _ => ("SRGB", Encoding::srgb(intent)),
        };
        let half_float =
            (1..=3).contains(&display) && (space != "SRGB" || meta.bit_depth.bits_per_sample() > 8);
        let width = image.width();
        let height = image.height();
        let frames = image.num_loaded_keyframes();
        let channels = meta
            .ec_info
            .iter()
            .map(|ec| {
                if ec.name.is_empty() {
                    format!("{:?}", ec.ty)
                } else {
                    ec.name.to_string()
                }
            })
            .collect();
        let loops = meta.animation.as_ref().map_or(1, |a| a.num_loops);
        let mut details = vec![
            ("Format".into(), "JPEG XL".into()),
            (
                "Bit depth".into(),
                format!("{} bits per sample", meta.bit_depth.bits_per_sample()),
            ),
            ("Frames".into(), frames.to_string()),
            (
                "Color encoding".into(),
                format!("{:?}", meta.colour_encoding),
            ),
            (
                "Intensity target".into(),
                format!("{} nits", meta.tone_mapping.intensity_target),
            ),
        ];
        if let Some(profile) = image.original_icc() {
            details.push(("Embedded ICC".into(), format!("{} bytes", profile.len())))
        }
        for ec in &meta.ec_info {
            details.push((
                "Extra channel".into(),
                format!(
                    "{} {:?} · {} bit",
                    &*ec.name,
                    ec.ty,
                    ec.bit_depth.bits_per_sample()
                ),
            ));
        }
        if display >= 0
            && let Ok(AuxBoxData::Data(raw)) = image.aux_boxes().first_exif()
        {
            let tiff = &raw.payload()[raw.tiff_header_offset() as usize..];
            if let Ok(exif) = exif::Reader::new().read_raw(tiff.to_vec()) {
                for f in exif.fields().take(100) {
                    details.push((
                        f.tag.to_string(),
                        f.display_value()
                            .with_unit(&exif)
                            .to_string()
                            .chars()
                            .take(500)
                            .collect(),
                    ));
                }
            }
        }
        if display >= 0
            && let AuxBoxData::Data(xml) = image.aux_boxes().first_xml()
        {
            details.push((
                "XMP".into(),
                String::from_utf8_lossy(&xml[..xml.len().min(16384)]).into_owned(),
            ))
        }
        let reconstruct = image.jpeg_reconstruction_status() == JpegReconstructionStatus::Available;
        let edge = if display == -2 {
            // Grid tiles are center-cropped. Give the short side enough pixels.
            ((edge as u64 * width.max(height) as u64).div_ceil(width.min(height) as u64))
                .min(edge as u64 * 4)
                .min(8192) as u32
        } else {
            edge
        };
        let (output_width, output_height) = size(width, height, edge);
        if display != 4 {
            image.request_color_encoding(encoding);
        }
        let preview = if frames == 0 {
            Some(Box::new(image.render_loading_frame()?))
        } else {
            None
        };
        Ok(Self {
            gainmap: None,
            source: Source::Jxl(Box::new(Mutex::new(image)), preview),
            info: Info {
                width,
                height,
                output_width,
                output_height,
                space,
                half_float,
                frames: frames.max(1),
                loops,
                channels,
                gainmap: None,
                reconstruct,
                details,
            },
        })
    }

    pub fn export(&self, writer: impl Write) -> Result<()> {
        match &self.source {
            Source::Jxl(img, _) => img.lock().unwrap().reconstruct_jpeg(writer),
            _ => Err("No JPEG reconstruction data".into()),
        }
    }

    // A reconstructed camera JPEG can use Android's subsampled IDCT. Keep
    // other orientations, HDR and extra channels on the JPEG XL renderer.
    pub fn thumbnail_jpeg(&self) -> Option<Vec<u8>> {
        if self.info.frames != 1 || !self.info.channels.is_empty() {
            return None;
        }
        let Source::Jxl(image, _) = &self.source else {
            return None;
        };
        let image = image.lock().ok()?;
        if image.image_header().metadata.orientation != 1 || image.hdr_type().is_some() {
            return None;
        }
        if let Some(preview) = embedded_jpeg_thumbnail(&image) {
            return Some(preview);
        }
        if !self.info.reconstruct {
            return None;
        }
        let mut data = vec![0u8; 12 * MIB];
        let mut remaining = &mut data[..];
        image.reconstruct_jpeg(&mut remaining).ok()?;
        let length = 12 * MIB - remaining.len();
        data.truncate(length);
        Some(data)
    }

    pub fn render(&self, index: usize, channel: i32, out: &mut [u8], pitch: usize) -> Result<i64> {
        let w = self.info.output_width as usize;
        let h = self.info.output_height as usize;
        let wide = self.info.half_float;
        let stride = if wide { 8 } else { 4 };
        if pitch < w * stride || out.len() != pitch * h || index >= self.info.frames {
            return Err("Frame buffer size or index is invalid".into());
        }
        let (img, preview) = match &self.source {
            Source::Pixels(bitmap) => {
                for (y, row) in out.chunks_exact_mut(pitch).enumerate() {
                    for (dst, src) in row[..w * stride]
                        .chunks_exact_mut(4)
                        .zip(bitmap.as_raw()[y * w * 4..(y + 1) * w * 4].chunks_exact(4))
                    {
                        let [r, g, b, a] = <[u8; 4]>::try_from(src).unwrap();
                        let premul = |c: u8| ((c as u16 * a as u16 + 127) / 255) as u8;
                        dst.copy_from_slice(&[premul(r), premul(g), premul(b), a]);
                    }
                }
                return Ok(0);
            }
            Source::Jxl(img, preview) => (img, preview),
        };
        let mut img = img.lock().unwrap();
        let sw = img.width() as usize;
        let sh = img.height() as usize;
        let associated = img
            .image_header()
            .metadata
            .ec_info
            .iter()
            .find_map(|ec| ec.alpha_associated())
            .unwrap_or(false);
        // A tile-sized output alone doesn't reduce the full-resolution
        // decoder buffers. Limit working memory for large composite frames.
        let band_rows =
            ((4_000_000u64 * h as u64) / (sw as u64 * sh as u64)).clamp(1, h as u64) as usize;
        let use_bands = preview.is_none() && channel < 0 && band_rows < h;
        let full_region = jxl_oxide::CropInfo {
            left: 0,
            top: 0,
            width: sw as u32,
            height: sh as u32,
        };
        let frame_duration = if use_bands {
            let mut duration = 0;
            for y in (0..h).step_by(band_rows) {
                let end = (y + band_rows).min(h);
                let boundary = |v: usize| {
                    if v == 0 {
                        0
                    } else if v == h {
                        sh
                    } else {
                        ((2 * v + 1) as u64 * sh as u64 / (2 * h) as u64) as usize
                    }
                };
                let top = boundary(y);
                img.set_image_region(jxl_oxide::CropInfo {
                    top: top as u32,
                    height: (boundary(end) - top) as u32,
                    ..full_region
                });
                let render = img.render_frame_cropped(index)?;
                self.write_rows(
                    [w, h, sh],
                    &render,
                    associated,
                    top,
                    y,
                    &mut out[y * pitch..end * pitch],
                    pitch,
                )?;
                duration = render.duration();
            }
            duration
        } else {
            let full;
            let render = if let Some(partial) = preview {
                partial.as_ref()
            } else {
                img.set_image_region(full_region);
                full = img.render_frame_cropped(index)?;
                &full
            };
            if channel >= 0 {
                let index = channel as usize;
                if index >= img.image_header().metadata.ec_info.len() {
                    return Err("Unknown extra channel".into());
                }
                let count = render.color_channels().len() + render.extra_channels().0.len();
                let bytes = img.width() as u64 * img.height() as u64 * count as u64 * 4;
                if bytes > 192 * MIB as u64 {
                    return Err("Extra channel view exceeds the memory budget".into());
                }
                let planes = render.image_planar();
                let plane = &planes[render.color_channels().len() + index];
                for (y, row) in out.chunks_exact_mut(pitch).enumerate() {
                    let sy = ((2 * y + 1) as u64 * plane.height() as u64 / (2 * h) as u64) as usize;
                    for (x, px) in row[..w * stride].chunks_exact_mut(stride).enumerate() {
                        let sx =
                            ((2 * x + 1) as u64 * plane.width() as u64 / (2 * w) as u64) as usize;
                        store_pixel(px, [plane.buf()[sy * plane.width() + sx]; 3], 1.0, wide);
                    }
                }
                return Ok(0);
            }
            self.write_rows(
                [w, h, render.stream().height() as usize],
                render,
                associated,
                0,
                0,
                out,
                pitch,
            )?;
            render.duration()
        };
        let delay = img
            .image_header()
            .metadata
            .animation
            .as_ref()
            .map_or(0, |a| {
                (1000.0 * frame_duration as f64 * a.tps_denominator as f64
                    / a.tps_numerator.max(1) as f64)
                    .round() as i64
            });
        Ok(delay)
    }

    pub fn render_region(
        &self,
        crop: jxl_oxide::CropInfo,
        output: [usize; 2],
        out: &mut [u8],
        pitch: usize,
    ) -> Result<()> {
        let Source::Jxl(img, _) = &self.source else {
            return Err("Region decode requires JPEG XL".into());
        };
        let mut img = img.lock().unwrap();
        if output.contains(&0)
            || crop.width == 0
            || crop.height == 0
            || crop
                .left
                .checked_add(crop.width)
                .is_none_or(|x| x > img.width())
            || crop
                .top
                .checked_add(crop.height)
                .is_none_or(|y| y > img.height())
            || output[0] > crop.width as usize
            || output[1] > crop.height as usize
            || pitch < output[0] * if self.info.half_float { 8 } else { 4 }
            || out.len() != pitch * output[1]
        {
            return Err("Invalid detail region".into());
        }
        let associated = img
            .image_header()
            .metadata
            .ec_info
            .iter()
            .find_map(|ec| ec.alpha_associated())
            .unwrap_or(false);
        img.set_image_region(crop);
        let frame = img.render_frame_cropped(0)?;
        self.write_rows(
            [output[0], output[1], crop.height as usize],
            &frame,
            associated,
            0,
            0,
            out,
            pitch,
        )
    }

    #[allow(clippy::too_many_arguments)]
    fn write_rows(
        &self,
        [w, h, source_height]: [usize; 3],
        render: &jxl_oxide::Render,
        associated: bool,
        top: usize,
        first_row: usize,
        out: &mut [u8],
        pitch: usize,
    ) -> Result<()> {
        let wide = self.info.half_float;
        let stride = if wide { 8 } else { 4 };
        let mut stream = render.stream();
        let channels = stream.channels() as usize;
        let sw = stream.width() as usize;
        let strip_height = stream.height() as usize;
        let mut row = vec![0.0f32; sw * channels];
        let offsets: Vec<usize> = (0..w)
            .map(|x| ((2 * x + 1) as u64 * sw as u64 / (2 * w) as u64) as usize * channels)
            .collect();
        let mut next = 0;
        for y in top..top + strip_height {
            if stream.write_to_buffer(&mut row) != row.len() {
                return Err("Incomplete frame".into());
            }
            let dst_y = first_row + next;
            if next >= out.len() / pitch
                || y != ((2 * dst_y + 1) as u64 * source_height as u64 / (2 * h) as u64) as usize
            {
                continue;
            }
            let dest = &mut out[next * pitch..next * pitch + w * stride];
            for (pixel, &pos) in dest.chunks_exact_mut(stride).zip(&offsets) {
                let samples = &row[pos..pos + channels];
                let (r, g, b, a) = match samples {
                    [v] => (*v, *v, *v, 1.0),
                    [v, a] => (*v, *v, *v, *a),
                    [r, g, b] => (*r, *g, *b, 1.0),
                    [r, g, b, a] => (*r, *g, *b, *a),
                    _ => return Err("Unsupported output channels".into()),
                };
                let m = if associated { 1.0 } else { a };
                store_pixel(pixel, [r * m, g * m, b * m], a, wide);
            }
            next += 1;
        }
        if next != out.len() / pitch {
            return Err("Incomplete frame rows".into());
        }
        Ok(())
    }
}

fn store_pixel(pixel: &mut [u8], rgb: [f32; 3], a: f32, wide: bool) {
    let rgba = [rgb[0], rgb[1], rgb[2], a];
    if wide {
        for (dst, v) in pixel.chunks_exact_mut(2).zip(rgba) {
            dst.copy_from_slice(&f16::from_f32(v).to_ne_bytes());
        }
    } else {
        pixel.copy_from_slice(&rgba.map(|v| (v.clamp(0.0, 1.0) * 255.0 + 0.5) as u8));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::Path;
    fn open(name: &str, edge: u32, mode: i32) -> Photo {
        let path = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("tests/fixtures")
            .join(name);
        Photo::open(File::open(path).unwrap(), name, edge, mode).unwrap()
    }
    #[test]
    fn jxl_budget_is_bounded_and_respects_low_memory_devices() {
        let gib = 1024 * MIB as u64;
        assert_eq!(jxl_budget_mib(0, false, true), 384);
        assert_eq!(jxl_budget_mib(2 * gib, false, true), 512);
        assert_eq!(jxl_budget_mib(3 * gib, false, true), 768);
        assert_eq!(jxl_budget_mib(16 * gib, false, true), 768);
        assert_eq!(jxl_budget_mib(16 * gib, true, true), 384);
        assert_eq!(jxl_budget_mib(16 * gib, false, false), 384);
    }
    #[test]
    fn lossless_alpha_and_extra_channel() {
        let p = open("alpha.jxl", 200, 0);
        assert_eq!((p.info.width, p.info.height), (10, 6));
        let mut bytes = vec![0; 44 * 6];
        p.render(0, -1, &mut bytes, 44).unwrap();
        assert_eq!(bytes[..8], [0, 255, 30, 255, 128, 0, 0, 128]);
        p.render(0, 0, &mut bytes, 44).unwrap();
        assert_eq!(bytes[..8], [255, 255, 255, 255, 128, 128, 128, 255]);
    }
    #[test]
    fn timed_animation() {
        let p = open("animation.jxl", 4, 0);
        assert_eq!(p.info.frames, 2);
        let mut bytes = vec![0; 4 * 3 * 4];
        assert_eq!(p.render(0, -1, &mut bytes, 16).unwrap(), 100);
        assert_eq!(&bytes[..4], &[255, 0, 0, 255]);
        assert_eq!(p.render(1, -1, &mut bytes, 16).unwrap(), 250);
        assert_eq!(&bytes[..4], &[0, 0, 255, 255]);
        assert!(p.render(2, -1, &mut bytes, 16).is_err());
    }
    #[test]
    fn large_jxl_preserves_sample_positions_across_strips() {
        // Lossless 2051 x 2053 fixture with alternating 65-row color bars.
        for (mode, edge) in [(-2, 89), (0, 89), (0, 1801)] {
            let p = open("bands.jxl", edge, mode);
            let (w, h) = (p.info.output_width as usize, p.info.output_height as usize);
            let mut pixels = vec![0; w * h * 4];
            p.render(0, -1, &mut pixels, w * 4).unwrap();
            for (i, px) in pixels.chunks_exact(4).enumerate() {
                let x = (2 * (i % w) + 1) * 2051 / (2 * w);
                let y = (2 * (i / w) + 1) * 2053 / (2 * h);
                let v = ((y / 65) % 2) as u8 * 255;
                let expected = if x < 918 {
                    [v, 255 - v, 0, 255]
                } else {
                    [0, v, 255 - v, 255]
                };
                assert_eq!(px, expected, "source pixel ({x}, {y})");
            }
        }
    }
    #[test]
    fn original_jpeg_is_byte_identical() {
        let p = open("jpeg.jxl", 100, 0);
        assert!(p.info.reconstruct);
        let mut original = Vec::new();
        p.export(&mut original).unwrap();
        assert_eq!(original, include_bytes!("../tests/fixtures/original.jpg"));
        let tile = open("jpeg.jxl", 1, -2);
        assert_eq!(tile.thumbnail_jpeg().as_deref(), Some(original.as_slice()));
        assert!(open("alpha.jxl", 1, -2).thumbnail_jpeg().is_none());
    }
    #[test]
    fn pq_keeps_high_bit_depth_samples() {
        let p = open("pq.jxl", 4, 2);
        assert_eq!(p.info.space, "BT2020_PQ");
        let mut bytes = vec![0; 32];
        p.render(0, -1, &mut bytes, 32).unwrap();
        for (pixel, source) in bytes.chunks_exact(8).zip([7000, 14000, 30000, 50000]) {
            let value = f16::from_ne_bytes([pixel[0], pixel[1]]).to_f32();
            assert!((value - source as f32 / 65535.0).abs() < 0.001);
        }
    }
    #[test]
    fn trailing_boxes_are_visible() {
        let p = open("metadata.jxl", 128, 0);
        assert!(
            p.info
                .details
                .iter()
                .any(|(k, v)| k == "Make" && v.contains("Rosper test camera"))
        );
        assert!(
            p.info
                .details
                .iter()
                .any(|(k, v)| k == "XMP" && v.contains("Rosper test"))
        );
    }
    #[test]
    fn jpeg2000_color_and_dimensions() {
        let p = open("lossless.jp2", 100, 0);
        assert_eq!((p.info.width, p.info.height), (2, 3));
        let mut pixels = [0; 24];
        p.render(0, -1, &mut pixels, 8).unwrap();
        assert_eq!(&pixels[..4], &[129, 34, 15, 255]);
    }
    #[test]
    fn hlg_preserves_transfer_function() {
        let p = open("hlg.jxl", 4, 2);
        assert_eq!(p.info.space, "BT2020_HLG");
        let mut bytes = [0; 32];
        p.render(0, -1, &mut bytes, 32).unwrap();
        assert!(
            (f16::from_ne_bytes([bytes[0], bytes[1]]).to_f32() - 7000.0 / 65535.0).abs() < 0.001
        );
    }
    #[test]
    fn gainmap_preserves_hdr_headroom() {
        let p = open("gainmap.jxl", 32, 2);
        let meta = p.info.gainmap.unwrap();
        assert_eq!(meta.display_max, 4.0);
        assert_eq!(meta.ratio_max, [4.; 3]);
        let map = p.gainmap.unwrap();
        let mut pixels = vec![0; 10 * 6 * 4];
        map.render(0, -1, &mut pixels, 40).unwrap();
        assert_eq!(&pixels[..4], &[0, 255, 30, 255]);
    }
    #[test]
    fn truncated_input_is_rejected() {
        assert!(
            read_jxl(
                &include_bytes!("../tests/fixtures/alpha.jxl")[..15],
                false,
                false
            )
            .is_err()
        );
    }

    /// Point ROSPER_JXL_CORPUS at a directory of JPEG XL input bitstreams.
    #[test]
    #[ignore]
    fn decode_corpus() {
        let directory = std::env::var("ROSPER_JXL_CORPUS").unwrap();
        let mut count = 0;
        for entry in std::fs::read_dir(directory).unwrap() {
            let path = entry.unwrap().path();
            if path.extension().is_none_or(|ext| ext != "jxl") {
                continue;
            }
            eprintln!("{}", path.display());
            let p = Photo::open(File::open(path).unwrap(), "input.jxl", 320, 1).unwrap();
            let pitch = p.info.output_width as usize * if p.info.half_float { 8 } else { 4 };
            let mut bytes = vec![0; pitch * p.info.output_height as usize];
            for frame in 0..p.info.frames {
                p.render(frame, -1, &mut bytes, pitch).unwrap();
            }
            count += 1;
        }
        assert!(count > 0);
        eprintln!("Rendered {count} inputs");
    }
}
