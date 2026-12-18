use half::{f16, slice::HalfFloatSliceExt};
use image::{DynamicImage, ImageDecoder, ImageFormat, ImageReader, imageops::FilterType};
use jxl_oxide::{
    AllocTracker, AuxBoxData, EnumColourEncoding as Encoding, HdrType, InitializeResult,
    JpegReconstructionStatus, JxlImage, JxlThreadPool, RenderingIntent,
};
use serde::Serialize;
use std::{
    fs::File,
    io::{BufRead, BufReader, Read, Write},
    sync::{Mutex, OnceLock},
};

pub type Result<T> = std::result::Result<T, Box<dyn std::error::Error + Send + Sync>>;
const MIB: usize = 1024 * 1024;
const BASE_JXL_BUDGET_MIB: usize = 384;
const MAX_JXL_BUDGET_MIB: usize = 768;
const BASE_BAND_PIXELS: u64 = 8_000_000;
const MAX_BAND_PIXELS: u64 = 24_000_000;
static POOL: OnceLock<JxlThreadPool> = OnceLock::new();
static BUDGET: OnceLock<JxlBudget> = OnceLock::new();

struct JxlBudget {
    tracker: AllocTracker,
    mib: usize,
}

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

fn band_pixel_budget(budget_mib: usize) -> u64 {
    if budget_mib <= BASE_JXL_BUDGET_MIB {
        BASE_BAND_PIXELS
    } else if budget_mib >= MAX_JXL_BUDGET_MIB {
        MAX_BAND_PIXELS
    } else {
        let span_mib = (MAX_JXL_BUDGET_MIB - BASE_JXL_BUDGET_MIB) as u64;
        BASE_BAND_PIXELS
            + (budget_mib - BASE_JXL_BUDGET_MIB) as u64 * (MAX_BAND_PIXELS - BASE_BAND_PIXELS)
                / span_mib
    }
}

pub(crate) fn configure_jxl_budget(total_memory: u64, low_ram: bool) {
    BUDGET.get_or_init(|| {
        let mib = jxl_budget_mib(total_memory, low_ram, cfg!(target_pointer_width = "64"));
        JxlBudget {
            tracker: AllocTracker::with_limit(mib * MIB),
            mib,
        }
    });
}

fn jxl_budget() -> &'static JxlBudget {
    // Android configures the tracker before opening the first native session.
    // Keep a conservative fallback there; allow the larger cap in host tests.
    BUDGET.get_or_init(|| {
        let mib = if cfg!(all(not(target_os = "android"), target_pointer_width = "64")) {
            MAX_JXL_BUDGET_MIB
        } else {
            BASE_JXL_BUDGET_MIB
        };
        JxlBudget {
            tracker: AllocTracker::with_limit(mib * MIB),
            mib,
        }
    })
}

struct LimitedWriter {
    buf: Vec<u8>,
    limit: usize,
}

impl LimitedWriter {
    fn new(initial_capacity: usize, limit: usize) -> Self {
        Self {
            buf: Vec::with_capacity(initial_capacity.min(limit)),
            limit,
        }
    }
}

impl Write for LimitedWriter {
    fn write(&mut self, data: &[u8]) -> std::io::Result<usize> {
        if data.len() > self.limit.saturating_sub(self.buf.len()) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::WriteZero,
                "Buffer limit exceeded",
            ));
        }
        self.buf.extend_from_slice(data);
        Ok(data.len())
    }

    fn flush(&mut self) -> std::io::Result<()> {
        Ok(())
    }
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
    #[serde(skip_serializing_if = "Option::is_none")]
    pub camera_summary: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub gps: Option<[f64; 2]>,
}

enum Source {
    Jxl(Box<Mutex<JxlImage>>, Option<Box<jxl_oxide::Render>>),
    Pixels(image::RgbaImage, bool),
}
pub struct Photo {
    source: Source,
    pub(crate) gainmap: Option<Box<Photo>>,
    pub info: Info,
}

#[derive(Default)]
struct RowScratch {
    f32_row: Vec<f32>,
    u8_row: Vec<u8>,
    offsets: Vec<usize>,
    rgba_row: Vec<f32>,
    f16_row: Vec<f16>,
}

fn tile_target_edge(w: u32, h: u32, edge: u32) -> u32 {
    // Grid tiles are center-cropped. Give the short side enough pixels.
    ((edge as u64 * w.max(h) as u64).div_ceil(w.min(h).max(1) as u64))
        .min(edge as u64 * 4)
        .min(8192) as u32
}

fn size(w: u32, h: u32, edge: u32) -> (u32, u32) {
    let longest = w.max(h);
    let edge = edge.clamp(1, 8192).min(longest) as u64;
    let scale = |n: u32| ((n as u64 * edge + longest as u64 / 2) / longest as u64).max(1) as u32;
    (scale(w), scale(h))
}

#[inline]
fn sample_coord(dst: usize, src_len: usize, dst_len: usize) -> usize {
    ((2 * dst + 1) as u64 * src_len as u64 / (2 * dst_len) as u64) as usize
}

#[inline(always)]
fn premul_u8(c: u8, a: u8) -> u8 {
    // Exact for all t = c * a + 127 in 0..=65152 (< 255 * 256).
    let t = c as u32 * a as u32 + 127;
    ((t + 1 + (t >> 8)) >> 8) as u8
}

#[inline(always)]
fn to_u8(v: f32) -> u8 {
    (v.clamp(0.0, 1.0) * 255.0 + 0.5) as u8
}

fn read_jxl(mut input: impl Read, preview: bool, first_frame: bool) -> Result<JxlImage> {
    let pool = POOL.get_or_init(|| {
        JxlThreadPool::rayon(Some(
            std::thread::available_parallelism()
                .map_or(2, |n| n.get())
                .min(4),
        ))
    });
    let budget = &jxl_budget().tracker;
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

fn exif_ascii(exif: &exif::Exif, tag: exif::Tag) -> Option<String> {
    let field = exif.get_field(tag, exif::In::PRIMARY)?;
    let exif::Value::Ascii(ref vals) = field.value else {
        return None;
    };
    let s = String::from_utf8_lossy(vals.first()?).trim().to_owned();
    (!s.is_empty()).then_some(s)
}

fn exif_rational_f64(exif: &exif::Exif, tag: exif::Tag) -> Option<f64> {
    let field = exif.get_field(tag, exif::In::PRIMARY)?;
    let exif::Value::Rational(ref vals) = field.value else {
        return None;
    };
    let r = vals.first()?;
    (r.denom != 0)
        .then(|| r.to_f64())
        .filter(|v| v.is_finite() && *v > 0.0)
}

fn combine_camera(make: Option<&str>, model: Option<&str>) -> Option<String> {
    match (make, model) {
        (Some(make), Some(model)) => {
            if model.to_lowercase().starts_with(&make.to_lowercase()) {
                Some(model.to_owned())
            } else {
                Some(format!("{make} {model}"))
            }
        }
        (Some(make), None) => Some(make.to_owned()),
        (None, Some(model)) => Some(model.to_owned()),
        (None, None) => None,
    }
}

fn format_focal(mm: f64) -> Option<String> {
    if !mm.is_finite() || mm <= 0.0 {
        return None;
    }
    let rounded = mm.round();
    if (mm - rounded).abs() < 0.05 {
        Some(format!("{rounded:.0} mm"))
    } else {
        Some(format!("{mm:.1} mm"))
    }
}

fn format_aperture(f_number: f64) -> Option<String> {
    if !f_number.is_finite() || f_number <= 0.0 {
        return None;
    }
    let rounded = f_number.round();
    if (f_number - rounded).abs() < 0.04 {
        Some(format!("f/{rounded:.0}"))
    } else {
        Some(format!("f/{f_number:.1}"))
    }
}

fn format_exposure(seconds: f64) -> Option<String> {
    if !seconds.is_finite() || seconds <= 0.0 {
        return None;
    }
    if seconds >= 0.5 {
        let whole = seconds.round();
        if (seconds - whole).abs() < 0.05 {
            Some(format!("{whole:.0} s"))
        } else {
            Some(format!("{seconds:.1} s"))
        }
    } else {
        let inv = (1.0 / seconds).round();
        if !inv.is_finite() || inv > u32::MAX as f64 {
            return None;
        }
        let denom = (inv as u64).max(2);
        Some(format!("1/{denom} s"))
    }
}

fn build_camera_summary(exif: &exif::Exif, width: u32, height: u32) -> Option<String> {
    let make = exif_ascii(exif, exif::Tag::Make);
    let model = exif_ascii(exif, exif::Tag::Model);
    let mut parts = Vec::new();
    if let Some(camera) = combine_camera(make.as_deref(), model.as_deref()) {
        parts.push(camera);
    }
    if let Some(focal) = exif_rational_f64(exif, exif::Tag::FocalLength).and_then(format_focal) {
        parts.push(focal);
    }
    if let Some(aperture) = exif_rational_f64(exif, exif::Tag::FNumber).and_then(format_aperture) {
        parts.push(aperture);
    }
    if let Some(shutter) =
        exif_rational_f64(exif, exif::Tag::ExposureTime).and_then(format_exposure)
    {
        parts.push(shutter);
    }
    if let Some(iso) = exif
        .get_field(exif::Tag::PhotographicSensitivity, exif::In::PRIMARY)
        .or_else(|| exif.get_field(exif::Tag::ISOSpeed, exif::In::PRIMARY))
        .and_then(|f| f.value.get_uint(0))
        .filter(|&v| v > 0)
    {
        parts.push(format!("ISO {iso}"));
    }
    if parts.is_empty() {
        return None;
    }
    if width > 0 && height > 0 {
        let megapixels = (width as f64 * height as f64) / 1_000_000.0;
        let mp = if megapixels >= 1.0 {
            format!("{megapixels:.1} MP")
        } else {
            format!("{megapixels:.2} MP")
        };
        parts.push(mp);
    }
    Some(parts.join(" · "))
}

fn dms_degrees(exif: &exif::Exif, tag: exif::Tag) -> Option<f64> {
    let field = exif.get_field(tag, exif::In::PRIMARY)?;
    let exif::Value::Rational(ref vals) = field.value else {
        return None;
    };
    let [d, m, s] = vals.as_slice() else {
        return None;
    };
    if d.denom == 0 || m.denom == 0 || s.denom == 0 {
        return None;
    }
    let deg = d.to_f64() + m.to_f64() / 60.0 + s.to_f64() / 3600.0;
    deg.is_finite().then_some(deg)
}

fn gps_ref_sign(exif: &exif::Exif, tag: exif::Tag, pos: u8, neg: u8) -> Option<f64> {
    let field = exif.get_field(tag, exif::In::PRIMARY)?;
    let exif::Value::Ascii(ref vals) = field.value else {
        return None;
    };
    let s = std::str::from_utf8(vals.first()?).ok()?.trim();
    if s.len() != 1 {
        return None;
    }
    let ch = s.as_bytes()[0].to_ascii_uppercase();
    if ch == pos {
        Some(1.0)
    } else if ch == neg {
        Some(-1.0)
    } else {
        None
    }
}

fn extract_gps(exif: &exif::Exif) -> Option<[f64; 2]> {
    let lat_sign = gps_ref_sign(exif, exif::Tag::GPSLatitudeRef, b'N', b'S')?;
    let lon_sign = gps_ref_sign(exif, exif::Tag::GPSLongitudeRef, b'E', b'W')?;
    let mut lat = dms_degrees(exif, exif::Tag::GPSLatitude)? * lat_sign;
    let mut lon = dms_degrees(exif, exif::Tag::GPSLongitude)? * lon_sign;
    if lat == 0.0 {
        lat = 0.0;
    }
    if lon == 0.0 {
        lon = 0.0;
    }
    ((-90.0..=90.0).contains(&lat) && (-180.0..=180.0).contains(&lon)).then_some([lat, lon])
}

fn render_full_frame(
    img: &mut JxlImage,
    index: usize,
    full_region: jxl_oxide::CropInfo,
) -> jxl_oxide::Result<jxl_oxide::Render> {
    if img.current_image_region() != full_region {
        img.set_image_region(full_region);
        return img.render_frame_cropped(index);
    }
    match img.render_frame_cropped(index) {
        Ok(render) => Ok(render),
        Err(err) => {
            // Long animations keep previously rendered keyframes cached in jxl-oxide.
            // Reset the cache once to reclaim budget and retry before propagating.
            img.set_image_region(full_region);
            img.render_frame_cropped(index).or(Err(err))
        }
    }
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
        let is_jp2 = signature.starts_with(b"\0\0\0\x0cjP  \r\n\x87\n")
            || signature.starts_with(&[0xff, 0x4f, 0xff, 0x51]);
        let (mut image, width, height, format) = if is_jp2 {
            let initial_cap = input
                .get_ref()
                .metadata()
                .map_or(0, |m| (m.len() as usize).min(256 * MIB + 1));
            let mut bytes = Vec::with_capacity(initial_cap);
            input.take((256 * MIB + 1) as u64).read_to_end(&mut bytes)?;
            if bytes.len() > 256 * MIB {
                return Err("File exceeds the decoder input budget".into());
            }
            let full = hayro_jpeg2000::Image::new(&bytes, &Default::default())
                .map_err(|e| format!("JPEG 2000: {e:?}"))?;
            let (full_w, full_h) = (full.width(), full.height());
            if full_w as u64 * full_h as u64 > 64_000_000 {
                return Err("JPEG 2000 exceeds pixel budget".into());
            }
            let target_edge = if display == -2 {
                tile_target_edge(full_w, full_h, edge)
            } else {
                edge
            };
            let decoder = if full_w.max(full_h) >= target_edge.saturating_mul(2) {
                let settings = hayro_jpeg2000::DecodeSettings {
                    target_resolution: Some((target_edge, target_edge)),
                    ..Default::default()
                };
                hayro_jpeg2000::Image::new(&bytes, &settings).unwrap_or(full)
            } else {
                full
            };
            (
                DynamicImage::from_decoder(decoder)?,
                full_w,
                full_h,
                "JPEG 2000".to_owned(),
            )
        } else {
            let format = image::guess_format(signature)
                .ok()
                .or_else(|| ImageFormat::from_path(name).ok())
                .ok_or("Unknown image format")?;
            if input
                .get_ref()
                .metadata()
                .is_ok_and(|m| m.len() > (256 * MIB) as u64)
            {
                return Err("File exceeds the decoder input budget".into());
            }
            let mut reader = ImageReader::with_format(input, format);
            let mut limits = image::Limits::default();
            limits.max_alloc = Some((256 * MIB) as u64);
            reader.limits(limits);
            let mut decoder = reader.into_decoder()?;
            let orientation = decoder.orientation()?;
            let mut image = DynamicImage::from_decoder(decoder)?;
            image.apply_orientation(orientation);
            let (w, h) = (image.width(), image.height());
            (image, w, h, format!("{format:?}"))
        };
        let opaque = !image.color().has_alpha();
        let target_edge = if display == -2 {
            tile_target_edge(width, height, edge)
        } else {
            edge
        };
        let (output_width, output_height) = size(width, height, target_edge);
        if (image.width(), image.height()) != (output_width, output_height) {
            image = match image {
                DynamicImage::ImageRgb8(rgb) => DynamicImage::ImageRgb8(image::imageops::resize(
                    &rgb,
                    output_width,
                    output_height,
                    FilterType::Triangle,
                )),
                DynamicImage::ImageLuma8(luma) => {
                    DynamicImage::ImageLuma8(image::imageops::resize(
                        &luma,
                        output_width,
                        output_height,
                        FilterType::Triangle,
                    ))
                }
                other => other.resize_exact(output_width, output_height, FilterType::Triangle),
            };
        }
        Ok(Self {
            gainmap: None,
            source: Source::Pixels(image.into_rgba8(), opaque),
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
                details: if display >= 0 && display != 4 {
                    vec![("Decoder".into(), format!("{format} · Rust"))]
                } else {
                    Vec::new()
                },
                camera_summary: None,
                gps: None,
            },
        })
    }

    fn jxl(mut image: JxlImage, edge: u32, display: i32) -> Result<Self> {
        let hdr = image.hdr_type();
        let intent = RenderingIntent::Relative;
        let meta = &image.image_header().metadata;
        let grayscale = meta.grayscale();
        let native_srgb = meta.colour_encoding.is_srgb();
        let (space, encoding) = match (display, hdr) {
            (2, Some(HdrType::Pq)) => ("BT2020_PQ", Encoding::bt2100_pq(intent)),
            (2, Some(HdrType::Hlg)) => ("BT2020_HLG", Encoding::bt2100_hlg(intent)),
            (_, None) if grayscale => ("SRGB", Encoding::gray_srgb(intent)),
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
        let include_details = display >= 0 && display != 4;
        let mut details = if include_details {
            let mut list = vec![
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
                list.push(("Embedded ICC".into(), format!("{} bytes", profile.len())))
            }
            for ec in &meta.ec_info {
                list.push((
                    "Extra channel".into(),
                    format!(
                        "{} {:?} · {} bit",
                        *ec.name,
                        ec.ty,
                        ec.bit_depth.bits_per_sample()
                    ),
                ));
            }
            list
        } else {
            Vec::new()
        };
        let mut camera_summary = None;
        let mut gps = None;
        if include_details
            && let Ok(AuxBoxData::Data(raw)) = image.aux_boxes().first_exif()
            && let Some(tiff) = raw.payload().get(raw.tiff_header_offset() as usize..)
            && tiff.len() <= 2 * MIB
            && let Ok(exif) = exif::Reader::new().read_raw(tiff.to_vec())
        {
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
            camera_summary = build_camera_summary(&exif, width, height);
            gps = extract_gps(&exif);
        }
        if include_details
            && let AuxBoxData::Data(xml) = image.aux_boxes().first_xml()
        {
            details.push((
                "XMP".into(),
                String::from_utf8_lossy(&xml[..xml.len().min(16384)]).into_owned(),
            ))
        }
        let reconstruct = image.jpeg_reconstruction_status() == JpegReconstructionStatus::Available;
        let edge = if display == -2 {
            tile_target_edge(width, height, edge)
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
                camera_summary,
                gps,
            },
        })
    }

    pub fn exif_bytes(&self) -> Option<Vec<u8>> {
        let Source::Jxl(image, _) = &self.source else {
            return None;
        };
        let image = image.lock().unwrap_or_else(|e| e.into_inner());
        let AuxBoxData::Data(raw) = image.aux_boxes().first_exif().ok()? else {
            return None;
        };
        let tiff = raw.payload().get(raw.tiff_header_offset() as usize..)?;
        if tiff.is_empty() || tiff.len() > 2 * MIB {
            return None;
        }
        Some(tiff.to_vec())
    }

    pub fn export(&self, writer: impl Write) -> Result<()> {
        match &self.source {
            Source::Jxl(img, _) => img
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .reconstruct_jpeg(writer),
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
        let mut writer = LimitedWriter::new(64 * 1024, 12 * MIB);
        image.reconstruct_jpeg(&mut writer).ok()?;
        Some(writer.buf)
    }

    pub fn render(&self, index: usize, channel: i32, out: &mut [u8], pitch: usize) -> Result<i64> {
        let w = self.info.output_width as usize;
        let h = self.info.output_height as usize;
        let wide = self.info.half_float;
        let stride = if wide { 8 } else { 4 };
        if w.checked_mul(stride).is_none_or(|min_pitch| pitch < min_pitch)
            || pitch.checked_mul(h).is_none_or(|len| out.len() != len)
            || index >= self.info.frames
        {
            return Err("Frame buffer size or index is invalid".into());
        }
        let (img, preview) = match &self.source {
            Source::Pixels(bitmap, opaque) => {
                let raw = bitmap.as_raw();
                if *opaque {
                    if pitch == w * 4 {
                        out.copy_from_slice(raw);
                    } else {
                        for (dst, src) in out.chunks_exact_mut(pitch).zip(raw.chunks_exact(w * 4)) {
                            dst[..w * 4].copy_from_slice(src);
                        }
                    }
                } else {
                    for (dst_row, src_row) in
                        out.chunks_exact_mut(pitch).zip(raw.chunks_exact(w * 4))
                    {
                        for (dst, src) in dst_row[..w * 4]
                            .as_chunks_mut::<4>()
                            .0
                            .iter_mut()
                            .zip(src_row.as_chunks::<4>().0)
                        {
                            let a = src[3];
                            *dst = [
                                premul_u8(src[0], a),
                                premul_u8(src[1], a),
                                premul_u8(src[2], a),
                                a,
                            ];
                        }
                    }
                }
                return Ok(0);
            }
            Source::Jxl(img, preview) => (img, preview),
        };
        let mut img = img.lock().unwrap_or_else(|e| e.into_inner());
        let sw = img.width() as usize;
        let sh = img.height() as usize;
        let meta = &img.image_header().metadata;
        let associated = meta
            .ec_info
            .iter()
            .find_map(|ec| ec.alpha_associated())
            .unwrap_or(false);
        let modular_8bit = meta.bit_depth.bits_per_sample() == 8
            && img
                .frame_header(index)
                .is_some_and(|fh| fh.encoding == jxl_oxide::frame::Encoding::Modular);
        let band_pixels = band_pixel_budget(jxl_budget().mib);
        // A tile-sized output alone doesn't reduce the full-resolution
        // decoder buffers. Limit working memory for large single-frame images
        // without invalidating inter-frame caches on animations.
        let use_bands = preview.is_none()
            && channel < 0
            && self.info.frames == 1
            && (sw as u64 * sh as u64) > band_pixels;
        let full_region = jxl_oxide::CropInfo {
            left: 0,
            top: 0,
            width: sw as u32,
            height: sh as u32,
        };
        let frame_duration = if use_bands {
            self.render_banded_with_fallback(
                &mut img,
                index,
                [w, h, sw, sh],
                associated,
                modular_8bit,
                band_pixels,
                out,
                pitch,
            )?
        } else if let Some(partial) = preview {
            if channel >= 0 {
                return self.render_extra_channel(&img, partial, channel as usize, out, pitch);
            }
            let mut scratch = RowScratch::default();
            self.write_rows(
                [w, h, partial.stream().height() as usize],
                partial,
                associated,
                modular_8bit,
                0,
                0,
                out,
                pitch,
                &mut scratch,
            )?;
            partial.duration()
        } else {
            match render_full_frame(&mut img, index, full_region) {
                Ok(full) => {
                    if channel >= 0 {
                        return self.render_extra_channel(
                            &img,
                            &full,
                            channel as usize,
                            out,
                            pitch,
                        );
                    }
                    let mut scratch = RowScratch::default();
                    self.write_rows(
                        [w, h, full.stream().height() as usize],
                        &full,
                        associated,
                        modular_8bit,
                        0,
                        0,
                        out,
                        pitch,
                        &mut scratch,
                    )?;
                    full.duration()
                }
                Err(err) if channel < 0 && (sw as u64 * sh as u64) > BASE_BAND_PIXELS => self
                    .render_banded_with_fallback(
                        &mut img,
                        index,
                        [w, h, sw, sh],
                        associated,
                        modular_8bit,
                        BASE_BAND_PIXELS,
                        out,
                        pitch,
                    )
                    .map_err(|_| err)?,
                Err(err) => return Err(err),
            }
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

    fn render_extra_channel(
        &self,
        img: &JxlImage,
        render: &jxl_oxide::Render,
        index: usize,
        out: &mut [u8],
        pitch: usize,
    ) -> Result<i64> {
        let w = self.info.output_width as usize;
        let h = self.info.output_height as usize;
        let wide = self.info.half_float;
        let stride = if wide { 8 } else { 4 };
        if index >= img.image_header().metadata.ec_info.len() {
            return Err("Unknown extra channel".into());
        }
        let count = render.color_channels().len() + render.extra_channels().0.len();
        let bytes = img.width() as u64 * img.height() as u64 * count as u64 * 4;
        if bytes > 192 * MIB as u64 {
            return Err("Extra channel view exceeds the memory budget".into());
        }
        let planes = render.image_planar();
        let plane = planes
            .get(render.color_channels().len() + index)
            .ok_or("Extra channel plane unavailable")?;
        let pw = plane.width();
        let ph = plane.height();
        let buf = plane.buf();
        let x_offsets: Vec<usize> = (0..w).map(|x| sample_coord(x, pw, w)).collect();
        if wide {
            let mut rgba_row = vec![0.0f32; w * 4];
            let mut f16_row = vec![f16::ZERO; w * 4];
            for (y, row) in out.chunks_exact_mut(pitch).enumerate() {
                let sy = sample_coord(y, ph, h);
                let src = &buf[sy * pw..(sy + 1) * pw];
                for (dst, &sx) in rgba_row.as_chunks_mut::<4>().0.iter_mut().zip(&x_offsets) {
                    let v = src[sx];
                    *dst = [v, v, v, 1.0];
                }
                write_f16_row(&mut row[..w * stride], &rgba_row, &mut f16_row);
            }
        } else {
            for (y, row) in out.chunks_exact_mut(pitch).enumerate() {
                let sy = sample_coord(y, ph, h);
                let src = &buf[sy * pw..(sy + 1) * pw];
                for (px, &sx) in row[..w * 4].as_chunks_mut::<4>().0.iter_mut().zip(&x_offsets) {
                    let v = to_u8(src[sx]);
                    *px = [v, v, v, 255];
                }
            }
        }
        Ok(0)
    }

    #[allow(clippy::too_many_arguments)]
    fn render_banded_with_fallback(
        &self,
        img: &mut JxlImage,
        index: usize,
        dims: [usize; 4],
        associated: bool,
        modular_8bit: bool,
        initial_band_pixels: u64,
        out: &mut [u8],
        pitch: usize,
    ) -> Result<u32> {
        let mut budget = initial_band_pixels;
        loop {
            match self.render_banded(img, index, dims, associated, modular_8bit, budget, out, pitch)
            {
                Ok(duration) => return Ok(duration),
                Err(_) if budget > BASE_BAND_PIXELS => budget = BASE_BAND_PIXELS,
                Err(_) if budget > BASE_BAND_PIXELS / 2 => budget = BASE_BAND_PIXELS / 2,
                Err(err) => return Err(err),
            }
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn render_banded(
        &self,
        img: &mut JxlImage,
        index: usize,
        [w, h, sw, sh]: [usize; 4],
        associated: bool,
        modular_8bit: bool,
        band_pixels: u64,
        out: &mut [u8],
        pitch: usize,
    ) -> Result<u32> {
        let max_src_rows = (band_pixels / sw.max(1) as u64).max(1) as usize;
        let group_dim = img
            .frame_header(index)
            .map_or(256, |fh| fh.group_dim() as usize)
            .max(1);
        let mut scratch = RowScratch::default();
        let mut duration = 0;
        let mut y = 0;
        while y < h {
            let top = sample_coord(y, sh, h);
            let mut target_bottom = (top + max_src_rows).min(sh);
            if target_bottom < sh {
                let aligned = (target_bottom / group_dim) * group_dim;
                if aligned > top {
                    target_bottom = aligned;
                }
            }
            let end = band_end_row(y, h, sh, target_bottom);
            let bottom = sample_coord(end - 1, sh, h) + 1;
            let region = jxl_oxide::CropInfo {
                left: 0,
                top: top as u32,
                width: sw as u32,
                height: (bottom - top) as u32,
            };
            if img.current_image_region() != region {
                img.set_image_region(region);
            }
            let render = img.render_frame_cropped(index)?;
            self.write_rows(
                [w, h, sh],
                &render,
                associated,
                modular_8bit,
                top,
                y,
                &mut out[y * pitch..end * pitch],
                pitch,
                &mut scratch,
            )?;
            duration = render.duration();
            y = end;
        }
        Ok(duration)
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
        let mut img = img.lock().unwrap_or_else(|e| e.into_inner());
        let stride = if self.info.half_float { 8 } else { 4 };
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
            || output[0]
                .checked_mul(stride)
                .is_none_or(|min_pitch| pitch < min_pitch)
            || pitch
                .checked_mul(output[1])
                .is_none_or(|len| out.len() != len)
        {
            return Err("Invalid detail region".into());
        }
        let meta = &img.image_header().metadata;
        let associated = meta
            .ec_info
            .iter()
            .find_map(|ec| ec.alpha_associated())
            .unwrap_or(false);
        let modular_8bit = meta.bit_depth.bits_per_sample() == 8
            && img
                .frame_header(0)
                .is_some_and(|fh| fh.encoding == jxl_oxide::frame::Encoding::Modular);
        if img.current_image_region() != crop {
            img.set_image_region(crop);
        }
        let frame = img.render_frame_cropped(0)?;
        let mut scratch = RowScratch::default();
        self.write_rows(
            [output[0], output[1], crop.height as usize],
            &frame,
            associated,
            modular_8bit,
            0,
            0,
            out,
            pitch,
            &mut scratch,
        )
    }

    #[allow(clippy::too_many_arguments)]
    fn write_rows(
        &self,
        [w, h, source_height]: [usize; 3],
        render: &jxl_oxide::Render,
        associated: bool,
        modular_8bit: bool,
        top: usize,
        first_row: usize,
        out: &mut [u8],
        pitch: usize,
        scratch: &mut RowScratch,
    ) -> Result<()> {
        let wide = self.info.half_float;
        let stride = if wide { 8 } else { 4 };
        let mut stream = render.stream();
        let channels = stream.channels() as usize;
        if !(1..=4).contains(&channels) {
            return Err("Unsupported output channels".into());
        }
        let sw = stream.width() as usize;
        let strip_height = stream.height() as usize;
        let out_rows = out.len() / pitch;
        if out_rows == 0 {
            return Ok(());
        }
        let contiguous = w == sw;
        if !contiguous && scratch.offsets.len() != w {
            scratch.offsets.clear();
            scratch
                .offsets
                .extend((0..w).map(|x| sample_coord(x, sw, w) * channels));
        }

        // For opaque 8-bit outputs, pulling u8 directly avoids i16/i32 -> f32 -> u8
        // conversion on 8-bit Modular images and cuts row buffer traffic 4x on 1:1/near-1:1 renders.
        let use_u8_stream = !wide
            && (channels == 1 || channels == 3)
            && (modular_8bit || h * 2 >= source_height);

        let mut next = 0;
        if use_u8_stream {
            let row_len = sw * channels;
            if scratch.u8_row.len() != row_len {
                scratch.u8_row.resize(row_len, 0);
            }
            for y in top..top + strip_height {
                if stream.write_to_buffer(&mut scratch.u8_row) != row_len {
                    return Err("Incomplete frame".into());
                }
                if y != sample_coord(first_row + next, source_height, h) {
                    continue;
                }
                let dest = &mut out[next * pitch..next * pitch + w * 4];
                pack_u8_stream_row(dest, &scratch.u8_row, &scratch.offsets, channels, contiguous);
                next += 1;
                if next == out_rows {
                    break;
                }
            }
        } else {
            let row_len = sw * channels;
            if scratch.f32_row.len() != row_len {
                scratch.f32_row.resize(row_len, 0.0);
            }
            if wide {
                if scratch.rgba_row.len() != w * 4 {
                    scratch.rgba_row.resize(w * 4, 0.0);
                }
                if scratch.f16_row.len() != w * 4 {
                    scratch.f16_row.resize(w * 4, f16::ZERO);
                }
            }
            for y in top..top + strip_height {
                if stream.write_to_buffer(&mut scratch.f32_row) != row_len {
                    return Err("Incomplete frame".into());
                }
                if y != sample_coord(first_row + next, source_height, h) {
                    continue;
                }
                let dest = &mut out[next * pitch..next * pitch + w * stride];
                if wide {
                    pack_f32_to_rgba_row(
                        &mut scratch.rgba_row,
                        &scratch.f32_row,
                        &scratch.offsets,
                        channels,
                        associated,
                        contiguous,
                    );
                    write_f16_row(dest, &scratch.rgba_row, &mut scratch.f16_row);
                } else {
                    pack_f32_to_u8_row(
                        dest,
                        &scratch.f32_row,
                        &scratch.offsets,
                        channels,
                        associated,
                        contiguous,
                    );
                }
                next += 1;
                if next == out_rows {
                    break;
                }
            }
        }
        if next != out_rows {
            return Err("Incomplete frame rows".into());
        }
        Ok(())
    }
}

fn band_end_row(y: usize, h: usize, sh: usize, target_bottom: usize) -> usize {
    let mut lo = y + 1;
    let mut hi = h;
    while lo < hi {
        let mid = lo + (hi - lo).div_ceil(2);
        if sample_coord(mid - 1, sh, h) < target_bottom {
            lo = mid;
        } else {
            hi = mid - 1;
        }
    }
    lo
}

fn write_f16_row(dest: &mut [u8], rgba_row: &[f32], f16_row: &mut [f16]) {
    f16_row.convert_from_f32_slice(rgba_row);
    for (dst, &bits) in dest
        .as_chunks_mut::<2>()
        .0
        .iter_mut()
        .zip(f16_row.reinterpret_cast())
    {
        *dst = bits.to_ne_bytes();
    }
}

fn pack_u8_stream_row(
    dest: &mut [u8],
    row: &[u8],
    offsets: &[usize],
    channels: usize,
    contiguous: bool,
) {
    let dst_px = dest.as_chunks_mut::<4>().0;
    match (channels, contiguous) {
        (3, true) => {
            for (dst, src) in dst_px.iter_mut().zip(row.as_chunks::<3>().0) {
                *dst = [src[0], src[1], src[2], 255];
            }
        }
        (3, false) => {
            for (dst, &pos) in dst_px.iter_mut().zip(offsets) {
                let src = &row[pos..pos + 3];
                *dst = [src[0], src[1], src[2], 255];
            }
        }
        (1, true) => {
            for (dst, &v) in dst_px.iter_mut().zip(row) {
                *dst = [v, v, v, 255];
            }
        }
        (1, false) => {
            for (dst, &pos) in dst_px.iter_mut().zip(offsets) {
                let v = row[pos];
                *dst = [v, v, v, 255];
            }
        }
        _ => unreachable!(),
    }
}

fn pack_f32_to_u8_row(
    dest: &mut [u8],
    row: &[f32],
    offsets: &[usize],
    channels: usize,
    associated: bool,
    contiguous: bool,
) {
    let dst_px = dest.as_chunks_mut::<4>().0;
    match (channels, associated, contiguous) {
        (3, _, true) => {
            for (dst, src) in dst_px.iter_mut().zip(row.as_chunks::<3>().0) {
                *dst = [to_u8(src[0]), to_u8(src[1]), to_u8(src[2]), 255];
            }
        }
        (3, _, false) => {
            for (dst, &pos) in dst_px.iter_mut().zip(offsets) {
                let src = &row[pos..pos + 3];
                *dst = [to_u8(src[0]), to_u8(src[1]), to_u8(src[2]), 255];
            }
        }
        (4, true, true) => {
            for (dst, src) in dst_px.iter_mut().zip(row.as_chunks::<4>().0) {
                *dst = [to_u8(src[0]), to_u8(src[1]), to_u8(src[2]), to_u8(src[3])];
            }
        }
        (4, false, true) => {
            for (dst, src) in dst_px.iter_mut().zip(row.as_chunks::<4>().0) {
                let a = src[3];
                *dst = [
                    to_u8(src[0] * a),
                    to_u8(src[1] * a),
                    to_u8(src[2] * a),
                    to_u8(a),
                ];
            }
        }
        (4, true, false) => {
            for (dst, &pos) in dst_px.iter_mut().zip(offsets) {
                let src = &row[pos..pos + 4];
                *dst = [to_u8(src[0]), to_u8(src[1]), to_u8(src[2]), to_u8(src[3])];
            }
        }
        (4, false, false) => {
            for (dst, &pos) in dst_px.iter_mut().zip(offsets) {
                let src = &row[pos..pos + 4];
                let a = src[3];
                *dst = [
                    to_u8(src[0] * a),
                    to_u8(src[1] * a),
                    to_u8(src[2] * a),
                    to_u8(a),
                ];
            }
        }
        (1, _, true) => {
            for (dst, &v) in dst_px.iter_mut().zip(row) {
                let c = to_u8(v);
                *dst = [c, c, c, 255];
            }
        }
        (1, _, false) => {
            for (dst, &pos) in dst_px.iter_mut().zip(offsets) {
                let c = to_u8(row[pos]);
                *dst = [c, c, c, 255];
            }
        }
        (2, true, true) => {
            for (dst, src) in dst_px.iter_mut().zip(row.as_chunks::<2>().0) {
                let c = to_u8(src[0]);
                *dst = [c, c, c, to_u8(src[1])];
            }
        }
        (2, false, true) => {
            for (dst, src) in dst_px.iter_mut().zip(row.as_chunks::<2>().0) {
                let a = src[1];
                let c = to_u8(src[0] * a);
                *dst = [c, c, c, to_u8(a)];
            }
        }
        (2, true, false) => {
            for (dst, &pos) in dst_px.iter_mut().zip(offsets) {
                let src = &row[pos..pos + 2];
                let c = to_u8(src[0]);
                *dst = [c, c, c, to_u8(src[1])];
            }
        }
        (2, false, false) => {
            for (dst, &pos) in dst_px.iter_mut().zip(offsets) {
                let src = &row[pos..pos + 2];
                let a = src[1];
                let c = to_u8(src[0] * a);
                *dst = [c, c, c, to_u8(a)];
            }
        }
        _ => unreachable!(),
    }
}

fn pack_f32_to_rgba_row(
    rgba_row: &mut [f32],
    row: &[f32],
    offsets: &[usize],
    channels: usize,
    associated: bool,
    contiguous: bool,
) {
    let dst_px = rgba_row.as_chunks_mut::<4>().0;
    match (channels, associated, contiguous) {
        (3, _, true) => {
            for (dst, src) in dst_px.iter_mut().zip(row.as_chunks::<3>().0) {
                *dst = [src[0], src[1], src[2], 1.0];
            }
        }
        (3, _, false) => {
            for (dst, &pos) in dst_px.iter_mut().zip(offsets) {
                let src = &row[pos..pos + 3];
                *dst = [src[0], src[1], src[2], 1.0];
            }
        }
        (4, true, true) => {
            rgba_row.copy_from_slice(&row[..rgba_row.len()]);
        }
        (4, false, true) => {
            for (dst, src) in dst_px.iter_mut().zip(row.as_chunks::<4>().0) {
                let a = src[3];
                *dst = [src[0] * a, src[1] * a, src[2] * a, a];
            }
        }
        (4, true, false) => {
            for (dst, &pos) in dst_px.iter_mut().zip(offsets) {
                dst.copy_from_slice(&row[pos..pos + 4]);
            }
        }
        (4, false, false) => {
            for (dst, &pos) in dst_px.iter_mut().zip(offsets) {
                let src = &row[pos..pos + 4];
                let a = src[3];
                *dst = [src[0] * a, src[1] * a, src[2] * a, a];
            }
        }
        (1, _, true) => {
            for (dst, &v) in dst_px.iter_mut().zip(row) {
                *dst = [v, v, v, 1.0];
            }
        }
        (1, _, false) => {
            for (dst, &pos) in dst_px.iter_mut().zip(offsets) {
                let v = row[pos];
                *dst = [v, v, v, 1.0];
            }
        }
        (2, true, true) => {
            for (dst, src) in dst_px.iter_mut().zip(row.as_chunks::<2>().0) {
                *dst = [src[0], src[0], src[0], src[1]];
            }
        }
        (2, false, true) => {
            for (dst, src) in dst_px.iter_mut().zip(row.as_chunks::<2>().0) {
                let a = src[1];
                let c = src[0] * a;
                *dst = [c, c, c, a];
            }
        }
        (2, true, false) => {
            for (dst, &pos) in dst_px.iter_mut().zip(offsets) {
                let src = &row[pos..pos + 2];
                *dst = [src[0], src[0], src[0], src[1]];
            }
        }
        (2, false, false) => {
            for (dst, &pos) in dst_px.iter_mut().zip(offsets) {
                let src = &row[pos..pos + 2];
                let a = src[1];
                let c = src[0] * a;
                *dst = [c, c, c, a];
            }
        }
        _ => unreachable!(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;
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
            for (i, px) in pixels.as_chunks::<4>().0.iter().enumerate() {
                let x = (2 * (i % w) + 1) * 2051 / (2 * w);
                let y = (2 * (i / w) + 1) * 2053 / (2 * h);
                let v = ((y / 65) % 2) as u8 * 255;
                let expected = if x < 918 {
                    [v, 255 - v, 0, 255]
                } else {
                    [0, v, 255 - v, 255]
                };
                assert_eq!(*px, expected, "source pixel ({x}, {y})");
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
        for (pixel, source) in bytes
            .as_chunks::<8>()
            .0
            .iter()
            .zip([7000, 14000, 30000, 50000])
        {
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

    #[test]
    fn premul_u8_matches_exact_division() {
        for a in 0u8..=255 {
            for c in 0u8..=255 {
                let expected = ((c as u16 * a as u16 + 127) / 255) as u8;
                assert_eq!(premul_u8(c, a), expected, "c={c} a={a}");
            }
        }
    }

    #[test]
    fn limited_writer_caps_without_over_allocating() {
        let mut w = LimitedWriter::new(64, 16);
        assert!(w.buf.capacity() <= 16);
        w.write_all(b"0123456789").unwrap();
        assert_eq!(w.buf, b"0123456789");
        assert!(w.write_all(b"abcdefg").is_err());
        assert_eq!(w.buf, b"0123456789");
        w.write_all(b"abcdef").unwrap();
        assert_eq!(w.buf, b"0123456789abcdef");
    }

    #[test]
    fn band_pixel_budget_scales_with_memory_budget() {
        assert_eq!(band_pixel_budget(384), 8_000_000);
        assert_eq!(band_pixel_budget(576), 16_000_000);
        assert_eq!(band_pixel_budget(768), 24_000_000);
    }

    #[test]
    fn banded_render_matches_sample_positions_for_small_band_budgets() {
        for (edge, budget) in [(89, 1_000_000u64), (1801, 2_000_000u64)] {
            let p = open("bands.jxl", edge, 0);
            let (w, h) = (p.info.output_width as usize, p.info.output_height as usize);
            let mut pixels = vec![0; w * h * 4];
            let Source::Jxl(img, _) = &p.source else {
                panic!("expected JXL");
            };
            let mut img = img.lock().unwrap();
            let (sw, sh) = (img.width() as usize, img.height() as usize);
            p.render_banded(&mut img, 0, [w, h, sw, sh], false, true, budget, &mut pixels, w * 4)
                .unwrap();
            for (i, px) in pixels.as_chunks::<4>().0.iter().enumerate() {
                let x = sample_coord(i % w, 2051, w);
                let y = sample_coord(i / w, 2053, h);
                let v = ((y / 65) % 2) as u8 * 255;
                let expected = if x < 918 {
                    [v, 255 - v, 0, 255]
                } else {
                    [0, v, 255 - v, 255]
                };
                assert_eq!(*px, expected, "edge={edge} budget={budget} source=({x}, {y})");
            }
        }
    }

    #[test]
    fn animation_preserves_image_region_cache_across_frames_and_loops() {
        let p = open("animation.jxl", 4, 0);
        let full = jxl_oxide::CropInfo {
            left: 0,
            top: 0,
            width: p.info.width,
            height: p.info.height,
        };
        let mut bytes = vec![0; 4 * 3 * 4];
        for _ in 0..2 {
            assert_eq!(p.render(0, -1, &mut bytes, 16).unwrap(), 100);
            assert_eq!(&bytes[..4], &[255, 0, 0, 255]);
            assert_eq!(p.render(1, -1, &mut bytes, 16).unwrap(), 250);
            assert_eq!(&bytes[..4], &[0, 0, 255, 255]);
        }
        let Source::Jxl(img, _) = &p.source else {
            panic!("expected JXL");
        };
        assert_eq!(img.lock().unwrap().current_image_region(), full);
    }

    #[test]
    fn grayscale_jxl_stays_srgb_without_f16_promotion() {
        let gray_jxl: &[u8] = &[
            0xff, 0x0a, 0x08, 0x10, 0x10, 0x14, 0x37, 0x02, 0x08, 0x00, 0x01, 0x00,
            0x28, 0x00, 0x4b, 0x18, 0x8b, 0x15, 0xc2, 0x49, 0x41, 0x4e, 0x00, 0x00,
        ];
        let image = read_jxl(gray_jxl, false, false).unwrap();
        let photo = Photo::jxl(image, 100, 2).unwrap();
        assert_eq!(photo.info.space, "SRGB");
        assert!(!photo.info.half_float);
        assert_eq!((photo.info.output_width, photo.info.output_height), (2, 2));
        let mut pixels = [0u8; 16];
        photo.render(0, -1, &mut pixels, 8).unwrap();
        for px in pixels.as_chunks::<4>().0 {
            assert_eq!(px, &[128, 128, 128, 255]);
        }
    }

    #[test]
    fn thumbnail_and_gainmap_skip_details_metadata() {
        let tile = open("metadata.jxl", 128, -2);
        assert!(tile.info.details.is_empty());
        assert!(tile.info.camera_summary.is_none());
        assert!(tile.info.gps.is_none());
        let tile_json = serde_json::to_string(&tile.info).unwrap();
        assert!(!tile_json.contains("camera_summary") && !tile_json.contains("gps"));
        let p = open("gainmap.jxl", 32, 2);
        assert!(p.gainmap.as_ref().unwrap().info.details.is_empty());
        assert!(p.gainmap.as_ref().unwrap().info.camera_summary.is_none());
        assert!(p.gainmap.as_ref().unwrap().info.gps.is_none());
        assert!(!p.info.details.is_empty());
    }

    #[test]
    fn pack_row_paths_match_reference_u8_and_f16() {
        let reference = |samples: &[f32], associated: bool| -> [f32; 4] {
            let (r, g, b, a) = match samples {
                [v] => (*v, *v, *v, 1.0),
                [v, a] => (*v, *v, *v, *a),
                [r, g, b] => (*r, *g, *b, 1.0),
                [r, g, b, a] => (*r, *g, *b, *a),
                _ => unreachable!(),
            };
            let m = if associated { 1.0 } else { a };
            [r * m, g * m, b * m, a]
        };

        let sw = 6;
        for channels in 1..=4 {
            let row: Vec<f32> = (0..sw * channels)
                .map(|i| ((i as f32 * 0.17) - 0.1).min(1.1))
                .collect();
            for contiguous in [true, false] {
                let w = if contiguous { sw } else { 4 };
                let offsets: Vec<usize> = (0..w)
                    .map(|x| sample_coord(x, sw, w) * channels)
                    .collect();
                for associated in [false, true] {
                    let mut out_u8 = vec![0u8; w * 4];
                    pack_f32_to_u8_row(&mut out_u8, &row, &offsets, channels, associated, contiguous);

                    let mut rgba_row = vec![0.0f32; w * 4];
                    let mut f16_row = vec![f16::ZERO; w * 4];
                    let mut out_f16 = vec![0u8; w * 8];
                    pack_f32_to_rgba_row(
                        &mut rgba_row,
                        &row,
                        &offsets,
                        channels,
                        associated,
                        contiguous,
                    );
                    write_f16_row(&mut out_f16, &rgba_row, &mut f16_row);

                    for x in 0..w {
                        let pos = if contiguous { x * channels } else { offsets[x] };
                        let expected_f32 = reference(&row[pos..pos + channels], associated);
                        let expected_u8 = expected_f32.map(to_u8);
                        assert_eq!(
                            &out_u8[x * 4..x * 4 + 4],
                            &expected_u8,
                            "u8 ch={channels} cont={contiguous} assoc={associated} x={x}"
                        );
                        let expected_f16: Vec<u8> = expected_f32
                            .iter()
                            .flat_map(|&v| f16::from_f32(v).to_ne_bytes())
                            .collect();
                        assert_eq!(
                            &out_f16[x * 8..x * 8 + 8],
                            expected_f16.as_slice(),
                            "f16 ch={channels} cont={contiguous} assoc={associated} x={x}"
                        );
                    }
                }
            }
        }
    }

    #[test]
    fn opaque_and_alpha_pixels_render_bit_exact() {
        let img_opaque = image::RgbaImage::from_raw(2, 2, vec![
            10, 20, 30, 255, 40, 50, 60, 255,
            70, 80, 90, 255, 100, 110, 120, 255,
        ])
        .unwrap();
        let make_photo = |img: image::RgbaImage, opaque: bool| Photo {
            source: Source::Pixels(img, opaque),
            gainmap: None,
            info: Info {
                width: 2,
                height: 2,
                output_width: 2,
                output_height: 2,
                space: "SRGB",
                half_float: false,
                frames: 1,
                loops: 1,
                reconstruct: false,
                channels: Vec::new(),
                gainmap: None,
                details: Vec::new(),
                camera_summary: None,
                gps: None,
            },
        };
        let p_opaque = make_photo(img_opaque, true);
        let mut tight = [0u8; 16];
        p_opaque.render(0, -1, &mut tight, 8).unwrap();
        assert_eq!(
            tight,
            [10, 20, 30, 255, 40, 50, 60, 255, 70, 80, 90, 255, 100, 110, 120, 255]
        );
        let mut padded = [0u8; 24];
        p_opaque.render(0, -1, &mut padded, 12).unwrap();
        assert_eq!(&padded[..8], &[10, 20, 30, 255, 40, 50, 60, 255]);
        assert_eq!(&padded[12..20], &[70, 80, 90, 255, 100, 110, 120, 255]);

        let img_alpha = image::RgbaImage::from_raw(2, 2, vec![
            255, 100, 50, 128, 200, 150, 100, 0,
            255, 255, 255, 255, 123, 45, 67, 89,
        ])
        .unwrap();
        let p_alpha = make_photo(img_alpha, false);
        let mut out = [0u8; 16];
        p_alpha.render(0, -1, &mut out, 8).unwrap();
        assert_eq!(&out[0..4], &[128, 50, 25, 128]);
        assert_eq!(&out[4..8], &[0, 0, 0, 0]);
        assert_eq!(&out[8..12], &[255, 255, 255, 255]);
        assert_eq!(
            &out[12..16],
            &[
                ((123u16 * 89 + 127) / 255) as u8,
                ((45u16 * 89 + 127) / 255) as u8,
                ((67u16 * 89 + 127) / 255) as u8,
                89
            ]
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

    fn build_exif(fields: &[exif::Field]) -> exif::Exif {
        let raw = build_exif_raw(fields);
        exif::Reader::new().read_raw(raw).unwrap()
    }

    fn build_exif_raw(fields: &[exif::Field]) -> Vec<u8> {
        let mut writer = exif::experimental::Writer::new();
        for f in fields {
            writer.push_field(f);
        }
        let mut buf = Cursor::new(Vec::new());
        writer.write(&mut buf, false).unwrap();
        buf.into_inner()
    }

    fn ascii_field(tag: exif::Tag, value: &[u8]) -> exif::Field {
        exif::Field {
            tag,
            ifd_num: exif::In::PRIMARY,
            value: exif::Value::Ascii(vec![value.to_vec()]),
        }
    }

    fn rational_field(tag: exif::Tag, values: &[(u32, u32)]) -> exif::Field {
        exif::Field {
            tag,
            ifd_num: exif::In::PRIMARY,
            value: exif::Value::Rational(
                values
                    .iter()
                    .map(|&(num, denom)| exif::Rational { num, denom })
                    .collect(),
            ),
        }
    }

    fn short_field(tag: exif::Tag, values: &[u16]) -> exif::Field {
        exif::Field {
            tag,
            ifd_num: exif::In::PRIMARY,
            value: exif::Value::Short(values.to_vec()),
        }
    }

    struct TempTestFile {
        path: std::path::PathBuf,
    }

    impl TempTestFile {
        fn new(ext: &str, bytes: &[u8]) -> Self {
            static COUNTER: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
            let id = COUNTER.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            let path = std::env::temp_dir()
                .join(format!("rosper_decoder_{}_{id}.{ext}", std::process::id()));
            std::fs::write(&path, bytes).unwrap();
            Self { path }
        }

        fn open_file(&self) -> File {
            File::open(&self.path).unwrap()
        }
    }

    impl Drop for TempTestFile {
        fn drop(&mut self) {
            let _ = std::fs::remove_file(&self.path);
        }
    }

    fn wrap_jxl_with_exif(codestream: &[u8], exif_tiff: &[u8]) -> Vec<u8> {
        let push_box = |out: &mut Vec<u8>, kind: &[u8; 4], payload: &[u8]| {
            out.extend_from_slice(&((8 + payload.len()) as u32).to_be_bytes());
            out.extend_from_slice(kind);
            out.extend_from_slice(payload);
        };
        let mut out = Vec::new();
        push_box(&mut out, b"JXL ", b"\r\n\x87\n");
        push_box(&mut out, b"ftyp", b"jxl \0\0\0\0jxl ");
        push_box(&mut out, b"jxlc", codestream);
        let mut exif_payload = Vec::with_capacity(4 + exif_tiff.len());
        exif_payload.extend_from_slice(&0u32.to_be_bytes());
        exif_payload.extend_from_slice(exif_tiff);
        push_box(&mut out, b"Exif", &exif_payload);
        out
    }

    #[test]
    fn gps_dms_parsing_validates_refs_denominators_and_bounds() {
        let sf = build_exif(&[
            ascii_field(exif::Tag::GPSLatitudeRef, b"N"),
            rational_field(exif::Tag::GPSLatitude, &[(37, 1), (46, 1), (2964, 100)]),
            ascii_field(exif::Tag::GPSLongitudeRef, b"W"),
            rational_field(exif::Tag::GPSLongitude, &[(122, 1), (25, 1), (984, 100)]),
        ]);
        let [lat, lon] = extract_gps(&sf).unwrap();
        assert!((lat - 37.7749).abs() < 1e-6);
        assert!((lon - (-122.4194)).abs() < 1e-6);

        let sydney = build_exif(&[
            ascii_field(exif::Tag::GPSLatitudeRef, b"s "),
            rational_field(exif::Tag::GPSLatitude, &[(33, 1), (52, 1), (8, 1)]),
            ascii_field(exif::Tag::GPSLongitudeRef, b"e"),
            rational_field(exif::Tag::GPSLongitude, &[(151, 1), (12, 1), (36, 1)]),
        ]);
        let [lat, lon] = extract_gps(&sydney).unwrap();
        assert!((lat - (-33.8688889)).abs() < 1e-6);
        assert!((lon - 151.21).abs() < 1e-6);

        // Zero latitude with 'S' normalizes -0.0 to 0.0.
        let zero_s = build_exif(&[
            ascii_field(exif::Tag::GPSLatitudeRef, b"S"),
            rational_field(exif::Tag::GPSLatitude, &[(0, 1), (0, 1), (0, 1)]),
            ascii_field(exif::Tag::GPSLongitudeRef, b"W"),
            rational_field(exif::Tag::GPSLongitude, &[(0, 1), (0, 1), (0, 1)]),
        ]);
        let zero_coords = extract_gps(&zero_s).unwrap();
        assert!(zero_coords[0].to_bits() == 0.0f64.to_bits());
        assert!(zero_coords[1].to_bits() == 0.0f64.to_bits());

        // Zero denominator in DMS.
        let bad_denom = build_exif(&[
            ascii_field(exif::Tag::GPSLatitudeRef, b"N"),
            rational_field(exif::Tag::GPSLatitude, &[(37, 1), (46, 0), (0, 1)]),
            ascii_field(exif::Tag::GPSLongitudeRef, b"E"),
            rational_field(exif::Tag::GPSLongitude, &[(10, 1), (0, 1), (0, 1)]),
        ]);
        assert!(extract_gps(&bad_denom).is_none());

        // Out-of-bounds latitude (> 90) and longitude (> 180).
        let bad_lat = build_exif(&[
            ascii_field(exif::Tag::GPSLatitudeRef, b"N"),
            rational_field(exif::Tag::GPSLatitude, &[(90, 1), (0, 1), (1, 1)]),
            ascii_field(exif::Tag::GPSLongitudeRef, b"E"),
            rational_field(exif::Tag::GPSLongitude, &[(10, 1), (0, 1), (0, 1)]),
        ]);
        assert!(extract_gps(&bad_lat).is_none());

        let bad_lon = build_exif(&[
            ascii_field(exif::Tag::GPSLatitudeRef, b"N"),
            rational_field(exif::Tag::GPSLatitude, &[(10, 1), (0, 1), (0, 1)]),
            ascii_field(exif::Tag::GPSLongitudeRef, b"W"),
            rational_field(exif::Tag::GPSLongitude, &[(180, 1), (1, 1), (0, 1)]),
        ]);
        assert!(extract_gps(&bad_lon).is_none());

        // Wrong rational count or invalid ref.
        let short_dms = build_exif(&[
            ascii_field(exif::Tag::GPSLatitudeRef, b"N"),
            rational_field(exif::Tag::GPSLatitude, &[(10, 1), (20, 1)]),
            ascii_field(exif::Tag::GPSLongitudeRef, b"E"),
            rational_field(exif::Tag::GPSLongitude, &[(10, 1), (20, 1), (0, 1)]),
        ]);
        assert!(extract_gps(&short_dms).is_none());

        let wrong_ref = build_exif(&[
            ascii_field(exif::Tag::GPSLatitudeRef, b"E"),
            rational_field(exif::Tag::GPSLatitude, &[(10, 1), (0, 1), (0, 1)]),
            ascii_field(exif::Tag::GPSLongitudeRef, b"E"),
            rational_field(exif::Tag::GPSLongitude, &[(10, 1), (0, 1), (0, 1)]),
        ]);
        assert!(extract_gps(&wrong_ref).is_none());

        // End-to-end JXL container with EXIF GPS and detail mode vs thumbnail mode.
        let exif_raw = build_exif_raw(&[
            ascii_field(exif::Tag::Make, b"Rosper"),
            ascii_field(exif::Tag::GPSLatitudeRef, b"S"),
            rational_field(exif::Tag::GPSLatitude, &[(12, 1), (30, 1), (0, 1)]),
            ascii_field(exif::Tag::GPSLongitudeRef, b"W"),
            rational_field(exif::Tag::GPSLongitude, &[(45, 1), (15, 1), (0, 1)]),
        ]);
        let jxl_bytes = wrap_jxl_with_exif(include_bytes!("../tests/fixtures/alpha.jxl"), &exif_raw);
        let jxl_file = TempTestFile::new("jxl", &jxl_bytes);
        let full = Photo::open(jxl_file.open_file(), "gps.jxl", 64, 0).unwrap();
        let gps = full.info.gps.unwrap();
        assert!((gps[0] - (-12.5)).abs() < 1e-6);
        assert!((gps[1] - (-45.25)).abs() < 1e-6);
        assert_eq!(full.info.camera_summary.as_deref(), Some("Rosper · 0.00 MP"));
        let full_json = serde_json::to_string(&full.info).unwrap();
        assert!(full_json.contains(r#""camera_summary":"Rosper · 0.00 MP""#));
        assert!(full_json.contains(r#""gps":[-12.5,-45.25]"#));

        let thumb = Photo::open(jxl_file.open_file(), "gps.jxl", 64, -2).unwrap();
        assert!(thumb.info.gps.is_none());
        assert!(thumb.info.camera_summary.is_none());
    }

    #[test]
    fn camera_summary_formats_and_deduplicates_exif() {
        let dedup = build_exif(&[
            ascii_field(exif::Tag::Make, b"Canon"),
            ascii_field(exif::Tag::Model, b"Canon EOS R5"),
            rational_field(exif::Tag::FocalLength, &[(50, 1)]),
            rational_field(exif::Tag::FNumber, &[(18, 10)]),
            rational_field(exif::Tag::ExposureTime, &[(1, 250)]),
            short_field(exif::Tag::PhotographicSensitivity, &[400]),
        ]);
        assert_eq!(
            build_camera_summary(&dedup, 8192, 5464).as_deref(),
            Some("Canon EOS R5 · 50 mm · f/1.8 · 1/250 s · ISO 400 · 44.8 MP")
        );

        let combined = build_exif(&[
            ascii_field(exif::Tag::Make, b"  Google "),
            ascii_field(exif::Tag::Model, b"Pixel 8 Pro "),
            rational_field(exif::Tag::FocalLength, &[(69, 10)]),
            rational_field(exif::Tag::FNumber, &[(20, 10)]),
            rational_field(exif::Tag::ExposureTime, &[(2, 1)]),
            short_field(exif::Tag::ISOSpeed, &[100]),
        ]);
        assert_eq!(
            build_camera_summary(&combined, 640, 480).as_deref(),
            Some("Google Pixel 8 Pro · 6.9 mm · f/2 · 2 s · ISO 100 · 0.31 MP")
        );

        let long_shutter = build_exif(&[
            ascii_field(exif::Tag::Model, b"X100V"),
            rational_field(exif::Tag::ExposureTime, &[(15, 10)]),
        ]);
        assert_eq!(
            build_camera_summary(&long_shutter, 4000, 3000).as_deref(),
            Some("X100V · 1.5 s · 12.0 MP")
        );

        let no_camera_tags = build_exif(&[short_field(exif::Tag::Orientation, &[1])]);
        assert!(build_camera_summary(&no_camera_tags, 4000, 3000).is_none());

        let meta = open("metadata.jxl", 128, 0);
        assert!(
            meta.info
                .camera_summary
                .as_deref()
                .is_some_and(|s| s.starts_with("Rosper test camera · "))
        );
    }

    #[test]
    fn render_region_rejects_invalid_bounds_and_buffers() {
        let jxl = open("alpha.jxl", 200, 0); // 10 x 6
        let valid_crop = jxl_oxide::CropInfo {
            left: 0,
            top: 0,
            width: 4,
            height: 4,
        };
        let mut buf = vec![0u8; 4 * 4 * 4];
        jxl.render_region(valid_crop, [4, 4], &mut buf, 16).unwrap();

        // Zero output dimensions.
        assert!(jxl.render_region(valid_crop, [0, 4], &mut [], 16).is_err());
        assert!(jxl.render_region(valid_crop, [4, 0], &mut [], 16).is_err());

        // Zero crop dimensions.
        let zero_crop = jxl_oxide::CropInfo {
            left: 0,
            top: 0,
            width: 0,
            height: 4,
        };
        assert!(jxl.render_region(zero_crop, [1, 4], &mut buf, 16).is_err());

        // Out-of-bounds and overflowing crop coordinates.
        let oob_crop = jxl_oxide::CropInfo {
            left: 8,
            top: 0,
            width: 4,
            height: 4,
        };
        assert!(jxl.render_region(oob_crop, [4, 4], &mut buf, 16).is_err());
        let overflow_crop = jxl_oxide::CropInfo {
            left: u32::MAX,
            top: 0,
            width: 1,
            height: 1,
        };
        assert!(jxl.render_region(overflow_crop, [1, 1], &mut buf[..4], 4).is_err());

        // Output larger than crop.
        let small_crop = jxl_oxide::CropInfo {
            left: 0,
            top: 0,
            width: 2,
            height: 2,
        };
        assert!(jxl.render_region(small_crop, [3, 2], &mut buf[..24], 12).is_err());

        // Pitch too small or buffer size mismatch / pitch * height overflow.
        assert!(jxl.render_region(valid_crop, [4, 4], &mut buf, 12).is_err());
        assert!(jxl.render_region(valid_crop, [4, 4], &mut buf[..60], 16).is_err());
        assert!(
            jxl.render_region(valid_crop, [4, 4], &mut buf, usize::MAX)
                .is_err()
        );

        // Non-JXL photo rejects render_region.
        let jp2 = open("lossless.jp2", 100, 0);
        let mut jp2_buf = [0u8; 16];
        assert!(
            jp2.render_region(
                jxl_oxide::CropInfo {
                    left: 0,
                    top: 0,
                    width: 2,
                    height: 2,
                },
                [2, 2],
                &mut jp2_buf,
                8,
            )
            .is_err()
        );
    }

    #[test]
    fn luma8_fallback_decodes_and_resizes_grayscale_png() {
        let gray = image::GrayImage::from_fn(12, 8, |x, _| {
            if x < 6 {
                image::Luma([40])
            } else {
                image::Luma([200])
            }
        });
        let mut png_bytes = Cursor::new(Vec::new());
        DynamicImage::ImageLuma8(gray)
            .write_to(&mut png_bytes, ImageFormat::Png)
            .unwrap();
        let file = TempTestFile::new("png", &png_bytes.into_inner());
        let photo = Photo::open(file.open_file(), "gray.png", 6, 0).unwrap();
        assert_eq!((photo.info.width, photo.info.height), (12, 8));
        assert_eq!((photo.info.output_width, photo.info.output_height), (6, 4));
        assert_eq!(photo.info.space, "SRGB");

        let mut out = vec![0u8; 6 * 4 * 4];
        photo.render(0, -1, &mut out, 6 * 4).unwrap();
        assert_eq!(&out[0..4], &[40, 40, 40, 255]);
        assert_eq!(&out[5 * 4..6 * 4], &[200, 200, 200, 255]);
    }

    #[test]
    fn exif_bytes_returns_raw_tiff_payload_for_jxl_only() {
        let exif_raw = build_exif_raw(&[
            ascii_field(exif::Tag::Make, b"RosperCam"),
            ascii_field(exif::Tag::Model, b"RC-1"),
            ascii_field(exif::Tag::GPSLatitudeRef, b"N"),
            rational_field(exif::Tag::GPSLatitude, &[(37, 1), (46, 1), (2964, 100)]),
            ascii_field(exif::Tag::GPSLongitudeRef, b"W"),
            rational_field(exif::Tag::GPSLongitude, &[(122, 1), (25, 1), (984, 100)]),
        ]);
        let jxl_bytes = wrap_jxl_with_exif(include_bytes!("../tests/fixtures/alpha.jxl"), &exif_raw);
        let jxl_file = TempTestFile::new("jxl", &jxl_bytes);
        let photo = Photo::open(jxl_file.open_file(), "with_exif.jxl", 64, 0).unwrap();
        let extracted = photo.exif_bytes().expect("expected raw TIFF EXIF bytes");
        assert_eq!(extracted, exif_raw);
        let parsed = exif::Reader::new().read_raw(extracted).unwrap();
        assert_eq!(
            exif_ascii(&parsed, exif::Tag::Make).as_deref(),
            Some("RosperCam")
        );
        assert!(extract_gps(&parsed).is_some());

        // Non-zero tiff_header_offset inside the JXL Exif box (e.g. "Exif\0\0" preamble).
        let push_box = |out: &mut Vec<u8>, kind: &[u8; 4], payload: &[u8]| {
            out.extend_from_slice(&((8 + payload.len()) as u32).to_be_bytes());
            out.extend_from_slice(kind);
            out.extend_from_slice(payload);
        };
        let mut offset_jxl = Vec::new();
        push_box(&mut offset_jxl, b"JXL ", b"\r\n\x87\n");
        push_box(&mut offset_jxl, b"ftyp", b"jxl \0\0\0\0jxl ");
        push_box(
            &mut offset_jxl,
            b"jxlc",
            include_bytes!("../tests/fixtures/alpha.jxl"),
        );
        let mut offset_exif = Vec::with_capacity(4 + 6 + exif_raw.len());
        offset_exif.extend_from_slice(&6u32.to_be_bytes());
        offset_exif.extend_from_slice(b"Exif\0\0");
        offset_exif.extend_from_slice(&exif_raw);
        push_box(&mut offset_jxl, b"Exif", &offset_exif);
        let offset_file = TempTestFile::new("jxl", &offset_jxl);
        let offset_photo = Photo::open(offset_file.open_file(), "offset_exif.jxl", 64, 0).unwrap();
        assert_eq!(offset_photo.exif_bytes().as_deref(), Some(exif_raw.as_slice()));

        // Existing metadata.jxl fixture exposes valid EXIF TIFF bytes.
        let meta = open("metadata.jxl", 128, 0);
        let meta_exif = meta.exif_bytes().expect("metadata.jxl should expose EXIF");
        let parsed_meta = exif::Reader::new().read_raw(meta_exif).unwrap();
        assert_eq!(
            exif_ascii(&parsed_meta, exif::Tag::Make).as_deref(),
            Some("Rosper test camera")
        );

        // JXL without EXIF box and non-JXL images return None.
        assert!(open("alpha.jxl", 64, 0).exif_bytes().is_none());
        assert!(open("lossless.jp2", 64, 0).exif_bytes().is_none());
    }
}
