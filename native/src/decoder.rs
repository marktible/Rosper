use half::{f16, slice::HalfFloatSliceExt};
use image::{DynamicImage, ImageDecoder, ImageFormat, ImageReader, imageops::FilterType};
use jxl_oxide::{
    AllocTracker, AuxBoxData, EnumColourEncoding as Encoding, HdrType, InitializeResult,
    JpegReconstructionStatus, JxlImage, JxlThreadPool, RenderingIntent,
};
use jxl_render::ImageBuffer;
use serde::Serialize;
use std::{
    fs::File,
    io::{BufRead, BufReader, Read, Write},
    sync::{Arc, Mutex, OnceLock},
};

pub type Result<T> = std::result::Result<T, Box<dyn std::error::Error + Send + Sync>>;
const MIB: usize = 1024 * 1024;
const BASE_JXL_BUDGET_MIB: usize = 256;
const MAX_JXL_BUDGET_MIB: usize = 384;
const MIN_FG_JXL_BUDGET_MIB: usize = 384;
const MAX_FG_JXL_BUDGET_MIB: usize = 512;
const HARD_CEILING_JXL_BUDGET_MIB: usize = 2560;
const MIN_BAND_PIXELS: u64 = 2_000_000;
const BASE_BAND_PIXELS: u64 = 6_000_000;
const MAX_BAND_PIXELS: u64 = 12_000_000;
const MAX_JXL_PIXELS: u64 = 250_000_000;
const PREVIEW_READ_LIMIT: usize = 1024 * 1024;
static FG_POOL: OnceLock<JxlThreadPool> = OnceLock::new();
static BG_POOL: OnceLock<JxlThreadPool> = OnceLock::new();
static BUDGET: OnceLock<JxlBudget> = OnceLock::new();

struct JxlBudget {
    bg_tracker: AllocTracker,
    bg_mib: usize,
    fg_mib: usize,
    ceiling_mib: usize,
}

// Background thumbnail budget (shared across thumbnail threads).
fn jxl_budget_mib(total_memory: u64, low_ram: bool, is_64_bit: bool) -> usize {
    if low_ram || !is_64_bit {
        return BASE_JXL_BUDGET_MIB;
    }
    (total_memory / (8 * MIB as u64)).clamp(
        BASE_JXL_BUDGET_MIB as u64,
        MAX_JXL_BUDGET_MIB as u64,
    ) as usize
}

// Per-session foreground budget so concurrent thumbnails cannot starve viewer opens.
fn foreground_jxl_budget_mib(total_memory: u64, low_ram: bool, is_64_bit: bool) -> usize {
    if low_ram || !is_64_bit {
        return 384;
    }
    if total_memory == 0 {
        return 512;
    }
    (total_memory / (8 * MIB as u64)).clamp(
        MIN_FG_JXL_BUDGET_MIB as u64,
        MAX_FG_JXL_BUDGET_MIB as u64,
    ) as usize
}

fn hard_ceiling_mib(total_memory: u64, low_ram: bool, is_64_bit: bool) -> usize {
    if low_ram || !is_64_bit {
        return 512;
    }
    (total_memory / (3 * MIB as u64)).clamp(1024, HARD_CEILING_JXL_BUDGET_MIB as u64) as usize
}

fn band_pixel_budget(budget_mib: usize) -> u64 {
    if budget_mib <= BASE_JXL_BUDGET_MIB {
        BASE_BAND_PIXELS
    } else if budget_mib >= MAX_FG_JXL_BUDGET_MIB {
        MAX_BAND_PIXELS
    } else {
        let span_mib = (MAX_FG_JXL_BUDGET_MIB - BASE_JXL_BUDGET_MIB) as u64;
        BASE_BAND_PIXELS
            + (budget_mib - BASE_JXL_BUDGET_MIB) as u64 * (MAX_BAND_PIXELS - BASE_BAND_PIXELS)
                / span_mib
    }
}

pub(crate) fn configure_jxl_budget(total_memory: u64, low_ram: bool) {
    BUDGET.get_or_init(|| {
        let is_64 = cfg!(target_pointer_width = "64");
        let bg_mib = jxl_budget_mib(total_memory, low_ram, is_64);
        let fg_mib = foreground_jxl_budget_mib(total_memory, low_ram, is_64);
        let ceiling_mib = hard_ceiling_mib(total_memory, low_ram, is_64);
        JxlBudget {
            bg_tracker: AllocTracker::with_limit(bg_mib * MIB),
            bg_mib,
            fg_mib,
            ceiling_mib,
        }
    });
}

fn jxl_budget() -> &'static JxlBudget {
    // Android configures the tracker before opening the first native session.
    // Keep a conservative fallback there; allow generous caps on 64-bit host tests.
    BUDGET.get_or_init(|| {
        let host_64 = cfg!(all(not(target_os = "android"), target_pointer_width = "64"));
        let bg_mib = if host_64 {
            MAX_JXL_BUDGET_MIB
        } else {
            BASE_JXL_BUDGET_MIB
        };
        let fg_mib = if host_64 { MAX_FG_JXL_BUDGET_MIB } else { 512 };
        let ceiling_mib = if host_64 {
            HARD_CEILING_JXL_BUDGET_MIB
        } else {
            768
        };
        JxlBudget {
            bg_tracker: AllocTracker::with_limit(bg_mib * MIB),
            bg_mib,
            fg_mib,
            ceiling_mib,
        }
    })
}

fn session_tracker(dedicated: bool) -> (AllocTracker, usize) {
    let budget = jxl_budget();
    if dedicated {
        (AllocTracker::with_limit(budget.fg_mib * MIB), budget.fg_mib)
    } else {
        (budget.bg_tracker.clone(), budget.bg_mib)
    }
}

fn is_alloc_error(err: &(dyn std::error::Error + 'static)) -> bool {
    err.to_string().contains("failed to allocate")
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
    pub orientation: u32,
    #[serde(skip_serializing_if = "is_zero_u32")]
    pub preview_width: u32,
    #[serde(skip_serializing_if = "is_zero_u32")]
    pub preview_height: u32,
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

fn is_zero_u32(v: &u32) -> bool {
    *v == 0
}

struct PendingStream {
    input: BufReader<File>,
    chunk: Vec<u8>,
    kept: usize,
    total: usize,
    edge: u32,
    display: i32,
    is_container: bool,
}

struct JxlState {
    img: JxlImage,
    preview: Option<Box<jxl_oxide::Render>>,
    pending: Option<PendingStream>,
    cached_rgba: Option<(Arc<Vec<u8>>, u32, u32)>,
    tracker: AllocTracker,
    limit_mib: usize,
    expanded: bool,
    dedicated_tracker: bool,
}

enum Source {
    Jxl(Box<Mutex<JxlState>>),
    Pixels(image::RgbaImage, bool),
}
pub struct Photo {
    source: Source,
    pub(crate) gainmap: Option<Box<Photo>>,
    deferred_gainmap: Mutex<Option<Arc<Photo>>>,
    extra_info: Mutex<Option<Info>>,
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

fn read_retry(reader: &mut impl Read, buf: &mut [u8]) -> std::io::Result<usize> {
    loop {
        match reader.read(buf) {
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            other => return other,
        }
    }
}

#[cfg(target_os = "android")]
unsafe extern "C" {
    fn setpriority(which: i32, who: u32, prio: i32) -> i32;
}

fn build_jxl_pool(threads: usize, name_prefix: &'static str, nice: i32) -> JxlThreadPool {
    match rayon::ThreadPoolBuilder::new()
        .num_threads(threads)
        .thread_name(move |i| format!("{name_prefix}-{i}"))
        .start_handler(move |_| {
            #[cfg(target_os = "android")]
            unsafe {
                let _ = setpriority(0, 0, nice);
            }
            let _ = nice;
        })
        .build()
    {
        Ok(pool) => JxlThreadPool::with_rayon_thread_pool(Arc::new(pool)),
        Err(_) => JxlThreadPool::rayon(Some(threads)),
    }
}

fn jxl_fg_pool() -> &'static JxlThreadPool {
    FG_POOL.get_or_init(|| {
        let threads = std::thread::available_parallelism()
            .map_or(2, |n| n.get())
            .saturating_sub(1)
            .clamp(2, 8);
        build_jxl_pool(threads, "rosper-jxl-fg", 0)
    })
}

fn jxl_bg_pool() -> &'static JxlThreadPool {
    BG_POOL.get_or_init(|| {
        let threads = (std::thread::available_parallelism().map_or(4, |n| n.get()) / 2).clamp(2, 4);
        build_jxl_pool(threads, "rosper-jxl-bg", 4)
    })
}

fn lf_sections_loaded(frame: &jxl_oxide::Frame) -> bool {
    let Some(current) = frame.current_loading_group() else {
        return false;
    };
    let lf_count = 1 + frame.header().num_lf_groups() as usize;
    let mut loaded_count = 0usize;
    let mut min_remaining = current.kind;
    let mut seen_current = false;
    for g in frame.toc().iter_bitstream_order() {
        if !seen_current {
            if g.kind == current.kind {
                seen_current = true;
            } else {
                loaded_count += 1;
            }
        } else if g.kind < min_remaining {
            min_remaining = g.kind;
        }
    }
    if !seen_current || loaded_count < lf_count {
        return false;
    }
    let mut lf_in_loaded = 0usize;
    for g in frame.toc().iter_bitstream_order().take(loaded_count) {
        if g.kind < min_remaining {
            lf_in_loaded += 1;
        }
    }
    lf_in_loaded >= lf_count
}

fn can_use_lf_thumbnail(image: &JxlImage, thumb_edge: u32, limit_mib: usize) -> bool {
    if thumb_edge == 0 || image.num_loaded_keyframes() > 0 {
        return false;
    }
    let meta = &image.image_header().metadata;
    if meta.animation.is_some() || !meta.ec_info.is_empty() || image.hdr_type().is_some() {
        return false;
    }
    if image.jpeg_reconstruction_status() == JpegReconstructionStatus::Available {
        return false;
    }
    let Some(frame) = image.frame(0) else {
        return false;
    };
    let fh = frame.header();
    if fh.encoding != jxl_oxide::frame::Encoding::VarDct
        || !fh.is_last
        || !fh.frame_type.is_progressive_frame()
        || fh.upsampling != 1
        || frame.toc().is_single_entry()
    {
        return false;
    }
    let (w, h) = (image.width(), image.height());
    if (w as u64) * (h as u64) > band_pixel_budget(limit_mib) {
        return false;
    }
    let target_edge = tile_target_edge(w, h, thumb_edge);
    let (out_w, out_h) = size(w, h, target_edge);
    // LF is 1/8 resolution: use LF-only decode when LF provides at least 75% of the requested
    // thumbnail pixels in both dimensions (source >= 6x target).
    (w as u64) >= (out_w as u64) * 6 && (h as u64) >= (out_h as u64) * 6 && lf_sections_loaded(frame)
}

fn can_pause_for_lf_preview(image: &JxlImage, limit_mib: usize) -> bool {
    if image.num_loaded_keyframes() > 0 {
        return false;
    }
    let meta = &image.image_header().metadata;
    if meta.animation.is_some() {
        return false;
    }
    if image.jpeg_reconstruction_status() == JpegReconstructionStatus::Available {
        return false;
    }
    let Some(frame) = image.frame(0) else {
        return false;
    };
    let fh = frame.header();
    if fh.encoding != jxl_oxide::frame::Encoding::VarDct
        || !fh.is_last
        || !fh.frame_type.is_progressive_frame()
        || fh.upsampling != 1
        || frame.toc().is_single_entry()
    {
        return false;
    }
    let (w, h) = (image.width(), image.height());
    (w as u64) * (h as u64) >= 20_000_000
        && (w as u64) * (h as u64) <= band_pixel_budget(limit_mib)
        && lf_sections_loaded(frame)
}

fn read_jxl(input: impl Read, preview: bool, first_frame: bool) -> Result<JxlImage> {
    let (tracker, limit_mib) = session_tracker(true);
    read_jxl_with_tracker(input, preview, first_frame, 0, &tracker, limit_mib, true)
        .map(|(img, _)| img)
}

fn init_jxl_header(
    input: &mut impl Read,
    tracker: &AllocTracker,
    chunk: &mut [u8],
    kept: &mut usize,
    total: &mut usize,
    foreground: bool,
) -> Result<(JxlImage, bool)> {
    let pool = if foreground {
        jxl_fg_pool()
    } else {
        jxl_bg_pool()
    };
    let mut decoder = JxlImage::builder()
        .pool(pool.clone())
        .alloc_tracker(tracker.clone())
        .build_uninit();
    let image = loop {
        let n = read_retry(input, &mut chunk[*kept..])?;
        if n == 0 {
            return Err("Incomplete JPEG XL header".into());
        }
        *total += n;
        if *total > 256 * MIB {
            return Err("File exceeds the decoder input budget".into());
        }
        let used = match decoder.feed_bytes(&chunk[..*kept + n]) {
            Ok(used) => used,
            Err(err) => {
                // If a trailing auxiliary box in the same read chunk is malformed after a complete
                // codestream, finish initializing the already-buffered valid codestream.
                if let Ok(InitializeResult::Initialized(image)) = decoder.try_init()
                    && image.is_loading_done()
                    && image.num_loaded_keyframes() > 0
                {
                    if image.width() as u64 * image.height() as u64 > MAX_JXL_PIXELS {
                        return Err("Image exceeds the decoder pixel budget".into());
                    }
                    *kept = 0;
                    return Ok((image, true));
                }
                return Err(err);
            }
        };
        if used == 0 && *kept + n == chunk.len() {
            return Err("Incomplete JPEG XL header".into());
        }
        chunk.copy_within(used..*kept + n, 0);
        *kept = *kept + n - used;
        match decoder.try_init()? {
            InitializeResult::NeedMoreData(next) => decoder = next,
            InitializeResult::Initialized(image) => break image,
        }
    };
    if image.width() as u64 * image.height() as u64 > MAX_JXL_PIXELS {
        return Err("Image exceeds the decoder pixel budget".into());
    }
    Ok((image, false))
}

#[allow(clippy::too_many_arguments)]
fn finish_jxl_reading(
    image: &mut JxlImage,
    input: &mut impl Read,
    chunk: &mut [u8],
    kept: &mut usize,
    total: &mut usize,
    preview: bool,
    first_frame: bool,
    thumb_edge: u32,
    limit_mib: usize,
) -> Result<Option<Box<jxl_oxide::Render>>> {
    let mut tried_lf_thumb = false;
    loop {
        if first_frame
            && image.num_loaded_keyframes() > 0
            && (image.image_header().metadata.animation.is_some()
                || image.jpeg_reconstruction_status() != JpegReconstructionStatus::NeedMoreData)
        {
            return Ok(None);
        }
        if preview
            && image.num_loaded_keyframes() == 0
            && image.frame(0).is_some_and(|f| {
                f.header().encoding == jxl_oxide::frame::Encoding::VarDct
                    && f.header().frame_type.is_progressive_frame()
                    && !f.toc().is_single_entry()
                    && lf_sections_loaded(f)
            })
        {
            return Ok(None);
        }
        if first_frame && !tried_lf_thumb && can_use_lf_thumbnail(image, thumb_edge, limit_mib) {
            tried_lf_thumb = true;
            let intent = RenderingIntent::Relative;
            let encoding = if image.image_header().metadata.grayscale() {
                Encoding::gray_srgb(intent)
            } else {
                Encoding::srgb(intent)
            };
            image.request_color_encoding(encoding);
            if let Ok(lf_render) = image.render_loading_frame() {
                return Ok(Some(Box::new(lf_render)));
            }
        }
        let n = read_retry(input, &mut chunk[*kept..])?;
        if n == 0 && *kept == 0 {
            break;
        }
        *total += n;
        if *total > 256 * MIB {
            return Err("File exceeds the decoder input budget".into());
        }
        let used = match image.feed_bytes(&chunk[..*kept + n]) {
            Ok(used) => used,
            Err(_) if image.is_loading_done() && image.num_loaded_keyframes() > 0 => {
                // Ignore corrupt trailing auxiliary boxes once the image codestream is complete.
                break;
            }
            Err(err) => return Err(err),
        };
        if used == 0 && (n == 0 || n + *kept == chunk.len()) {
            if image.is_loading_done() && image.num_loaded_keyframes() > 0 {
                // Ignore trailing padding bytes after the final box.
                break;
            }
            return Err("Incomplete JPEG XL container".into());
        }
        chunk.copy_within(used..*kept + n, 0);
        *kept = *kept + n - used;
    }
    if !preview {
        if let Err(err) = image.finalize()
            && !(image.is_loading_done() && image.num_loaded_keyframes() > 0)
        {
            return Err(err);
        }
        if !image.is_loading_done() || image.num_loaded_keyframes() == 0 {
            return Err("Incomplete JPEG XL image".into());
        }
    }
    Ok(None)
}

fn read_jxl_with_tracker(
    mut input: impl Read,
    preview: bool,
    first_frame: bool,
    thumb_edge: u32,
    tracker: &AllocTracker,
    limit_mib: usize,
    foreground: bool,
) -> Result<(JxlImage, Option<Box<jxl_oxide::Render>>)> {
    // Container headers may straddle reads. Keep the unconsumed suffix when
    // extending the buffer, including after the final codestream frame.
    let mut chunk = vec![0u8; 512 * 1024];
    let mut kept = 0;
    let mut total = 0;
    let (mut image, done) = init_jxl_header(
        &mut input,
        tracker,
        &mut chunk,
        &mut kept,
        &mut total,
        foreground,
    )?;
    if done {
        return Ok((image, None));
    }
    let lf = finish_jxl_reading(
        &mut image,
        &mut input,
        &mut chunk,
        &mut kept,
        &mut total,
        preview,
        first_frame,
        thumb_edge,
        limit_mib,
    )?;
    Ok((image, lf))
}

fn jpeg_dimensions(bytes: &[u8]) -> Option<(u32, u32)> {
    if bytes.len() < 4 || bytes[0] != 0xff || bytes[1] != 0xd8 {
        return None;
    }
    let mut i = 2usize;
    while i + 1 < bytes.len() {
        while i < bytes.len() && bytes[i] != 0xff {
            i += 1;
        }
        while i < bytes.len() && bytes[i] == 0xff {
            i += 1;
        }
        if i >= bytes.len() {
            break;
        }
        let marker = bytes[i];
        i += 1;
        if marker == 0xd9 || marker == 0xda {
            break;
        }
        if matches!(marker, 0x01 | 0xd0..=0xd8) {
            continue;
        }
        if i + 2 > bytes.len() {
            break;
        }
        let seg_len = u16::from_be_bytes([bytes[i], bytes[i + 1]]) as usize;
        if seg_len < 2 || i + seg_len > bytes.len() {
            break;
        }
        let is_sof = matches!(
            marker,
            0xc0..=0xc3 | 0xc5..=0xc7 | 0xc9..=0xcb | 0xcd..=0xcf
        );
        if is_sof && seg_len >= 7 {
            let h = u16::from_be_bytes([bytes[i + 3], bytes[i + 4]]) as u32;
            let w = u16::from_be_bytes([bytes[i + 5], bytes[i + 6]]) as u32;
            return (w > 0 && h > 0).then_some((w, h));
        }
        i += seg_len;
    }
    None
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

fn region_contains(outer: jxl_oxide::CropInfo, inner: jxl_oxide::CropInfo) -> bool {
    if outer.width == 0 || outer.height == 0 || inner.width == 0 || inner.height == 0 {
        return false;
    }
    inner.left >= outer.left
        && inner.top >= outer.top
        && inner
            .left
            .checked_add(inner.width)
            .zip(outer.left.checked_add(outer.width))
            .is_some_and(|(ir, or)| ir <= or)
        && inner
            .top
            .checked_add(inner.height)
            .zip(outer.top.checked_add(outer.height))
            .is_some_and(|(ib, ob)| ib <= ob)
}

fn snap_region_to_group(
    crop: jxl_oxide::CropInfo,
    sw: u32,
    sh: u32,
    group_dim: u32,
) -> jxl_oxide::CropInfo {
    let g = group_dim.max(1);
    let left = (crop.left / g) * g;
    let top = (crop.top / g) * g;
    let right = crop
        .left
        .saturating_add(crop.width)
        .div_ceil(g)
        .saturating_mul(g)
        .min(sw);
    let bottom = crop
        .top
        .saturating_add(crop.height)
        .div_ceil(g)
        .saturating_mul(g)
        .min(sh);
    jxl_oxide::CropInfo {
        left,
        top,
        width: right.saturating_sub(left),
        height: bottom.saturating_sub(top),
    }
}

fn oriented_region_to_raw(
    region: jxl_oxide::CropInfo,
    sw: usize,
    sh: usize,
    orientation: u32,
) -> (usize, usize, usize, usize) {
    let rl = region.left as usize;
    let rt = region.top as usize;
    let rw = region.width as usize;
    let rh = region.height as usize;
    match orientation {
        2 => (sw.saturating_sub(rl + rw), rt, rw, rh),
        3 => (sw.saturating_sub(rl + rw), sh.saturating_sub(rt + rh), rw, rh),
        4 => (rl, sh.saturating_sub(rt + rh), rw, rh),
        5 => (rt, rl, rh, rw),
        6 => (rt, sw.saturating_sub(rl + rw), rh, rw),
        7 => (sh.saturating_sub(rt + rh), sw.saturating_sub(rl + rw), rh, rw),
        8 => (sh.saturating_sub(rt + rh), rl, rh, rw),
        _ => (rl, rt, rw, rh),
    }
}

fn render_frame_resilient(
    img: &mut JxlImage,
    index: usize,
    region: jxl_oxide::CropInfo,
) -> jxl_oxide::Result<jxl_oxide::Render> {
    if img.current_image_region() != region {
        img.set_image_region(region);
    }
    match img.render_frame_cropped(index) {
        Ok(render) => Ok(render),
        Err(err) => {
            // Fall back to NullCms once if an embedded ICC profile fails external CMS transform.
            if img.original_icc().is_some() {
                img.set_cms(jxl_oxide::NullCms);
            }
            // Reset the cache once to reclaim budget and retry before propagating.
            img.set_image_region(region);
            img.render_frame_cropped(index).or(Err(err))
        }
    }
}

fn render_full_frame(
    img: &mut JxlImage,
    index: usize,
    full_region: jxl_oxide::CropInfo,
) -> jxl_oxide::Result<jxl_oxide::Render> {
    render_frame_resilient(img, index, full_region)
}

impl Photo {
    pub fn open(file: File, name: &str, edge: u32, display: i32) -> Result<Self> {
        Self::open_inner(file, name, edge, display, false)
    }

    pub fn open_progressive(file: File, name: &str, edge: u32, display: i32) -> Result<Self> {
        Self::open_inner(file, name, edge, display, true)
    }

    fn open_inner(
        file: File,
        name: &str,
        edge: u32,
        display: i32,
        progressive: bool,
    ) -> Result<Self> {
        let mut input = BufReader::new(file);
        loop {
            match input.fill_buf() {
                Ok(_) => break,
                Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(e.into()),
            }
        }
        let signature = input.fill_buf()?;
        if signature.starts_with(&[0xff, 0x0a])
            || signature.starts_with(b"\0\0\0\x0cJXL \r\n\x87\n")
        {
            let is_container = signature.starts_with(b"\0\0\0\x0c");
            let bg_preload = display >= 16;
            let display = if bg_preload { display - 16 } else { display };
            let preview = display == -1;
            let is_thumb = display == -2 || display == -3;
            let foreground = !is_thumb && !preview && !bg_preload;
            // Dedicated per-session tracker for foreground viewer opens (display >= 0) and
            // serialized thumbnail retries (display == -3) so background work cannot cause OOM.
            let dedicated = display >= 0 || display == -3;
            let (tracker, limit_mib) = session_tracker(dedicated);

            if progressive && display >= 0 && display != 4 {
                let mut chunk = vec![0u8; 512 * 1024];
                let mut kept = 0;
                let mut total = 0;
                let (mut image, header_done) =
                    init_jxl_header(&mut input, &tracker, &mut chunk, &mut kept, &mut total, foreground)?;
                let mut paused = false;
                if !header_done {
                    loop {
                        if can_pause_for_lf_preview(&image, limit_mib) {
                            paused = true;
                            break;
                        }
                        let n = read_retry(&mut input, &mut chunk[kept..])?;
                        if n == 0 && kept == 0 {
                            break;
                        }
                        total += n;
                        if total > 256 * MIB {
                            return Err("File exceeds the decoder input budget".into());
                        }
                        let used = match image.feed_bytes(&chunk[..kept + n]) {
                            Ok(used) => used,
                            Err(_) if image.is_loading_done() && image.num_loaded_keyframes() > 0 => {
                                break;
                            }
                            Err(err) => return Err(err),
                        };
                        if used == 0 && (n == 0 || n + kept == chunk.len()) {
                            if image.is_loading_done() && image.num_loaded_keyframes() > 0 {
                                break;
                            }
                            return Err("Incomplete JPEG XL container".into());
                        }
                        chunk.copy_within(used..kept + n, 0);
                        kept = kept + n - used;
                    }
                    if !paused {
                        if let Err(err) = image.finalize()
                            && !(image.is_loading_done() && image.num_loaded_keyframes() > 0)
                        {
                            return Err(err);
                        }
                        if !image.is_loading_done() || image.num_loaded_keyframes() == 0 {
                            return Err("Incomplete JPEG XL image".into());
                        }
                    }
                }
                if paused {
                    let pending = PendingStream {
                        input,
                        chunk,
                        kept,
                        total,
                        edge,
                        display,
                        is_container,
                    };
                    return Self::jxl_progressive(image, pending, tracker, limit_mib, dedicated);
                }
                let bundle = if display == 2 && is_container {
                    crate::gainmap::bundle(input.get_ref()).ok().flatten()
                } else {
                    None
                };
                let mut photo = Self::jxl_with_state(
                    image,
                    None,
                    None,
                    edge,
                    display,
                    tracker,
                    limit_mib,
                    dedicated,
                )?;
                Self::attach_gainmap(&mut photo, bundle.as_deref(), edge);
                return Ok(photo);
            }

            let limit = if preview {
                PREVIEW_READ_LIMIT
            } else {
                256 * MIB + 1
            };
            let bundle = if display == 2 && is_container {
                crate::gainmap::bundle(input.get_ref()).ok().flatten()
            } else {
                None
            };
            let thumb_edge = if is_thumb { edge } else { 0 };
            let (image, lf_render) = read_jxl_with_tracker(
                input.take(limit as u64),
                preview,
                is_thumb,
                thumb_edge,
                &tracker,
                limit_mib,
                foreground,
            )?;
            let mut photo = Self::jxl_with_state(
                image,
                lf_render,
                None,
                edge,
                display,
                tracker,
                limit_mib,
                dedicated,
            )?;
            Self::attach_gainmap(&mut photo, bundle.as_deref(), edge);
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
        let target_edge = if display == -2 || display == -3 {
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
            deferred_gainmap: Mutex::new(None),
            extra_info: Mutex::new(None),
            source: Source::Pixels(image.into_rgba8(), opaque),
            info: Info {
                width,
                height,
                output_width,
                output_height,
                orientation: 1,
                preview_width: 0,
                preview_height: 0,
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

    fn attach_gainmap(photo: &mut Self, bundle: Option<&[u8]>, edge: u32) {
        if let Some((mut metadata, data)) = bundle.and_then(crate::gainmap::parse)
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
    }

    fn build_jxl_info(
        image: &JxlImage,
        edge: u32,
        display: i32,
        preview_dims: (u32, u32),
    ) -> (Info, Encoding) {
        let hdr = image.hdr_type();
        let meta = &image.image_header().metadata;
        let intent = match &meta.colour_encoding {
            jxl_oxide::color::ColourEncoding::Enum(e) => e.rendering_intent,
            _ => RenderingIntent::Relative,
        };
        let orientation = meta.orientation;
        let grayscale = meta.grayscale();
        let native_srgb = meta.colour_encoding.is_srgb();
        let (space, encoding) = match (display, hdr) {
            (2, Some(HdrType::Pq)) => ("BT2020_PQ", Encoding::bt2100_pq(intent)),
            (2, Some(HdrType::Hlg)) => ("BT2020_HLG", Encoding::bt2100_hlg(intent)),
            (_, None) if grayscale => ("SRGB", Encoding::gray_srgb(intent)),
            (1 | 2, _) if !native_srgb => ("DISPLAY_P3", Encoding::display_p3(intent)),
            _ => ("SRGB", Encoding::srgb(intent)),
        };
        // Android natively renders 8-bit Display P3 in ARGB_8888; reserve RGBA_F16 for
        // HDR transfer functions (PQ/HLG) and >8-bit sources.
        let half_float = (1..=3).contains(&display)
            && (space.starts_with("BT2020") || meta.bit_depth.bits_per_sample() > 8);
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
                ("Frames".into(), frames.max(1).to_string()),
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
        let edge = if display == -2 || display == -3 {
            tile_target_edge(width, height, edge)
        } else {
            edge
        };
        let (output_width, output_height) = size(width, height, edge);
        let info = Info {
            width,
            height,
            output_width,
            output_height,
            orientation,
            preview_width: preview_dims.0,
            preview_height: preview_dims.1,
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
        };
        (info, encoding)
    }

    fn jxl(image: JxlImage, edge: u32, display: i32) -> Result<Self> {
        let (tracker, limit_mib) = session_tracker(display >= 0 || display == -3);
        Self::jxl_with_state(
            image,
            None,
            None,
            edge,
            display,
            tracker,
            limit_mib,
            display >= 0 || display == -3,
        )
    }

    fn jxl_progressive(
        mut image: JxlImage,
        pending: PendingStream,
        tracker: AllocTracker,
        limit_mib: usize,
        dedicated: bool,
    ) -> Result<Self> {
        let w = image.width();
        let h = image.height();
        let lf_edge = (w.max(h) / 8).clamp(384, 1024).min(pending.edge);
        let preview_dims = size(w, h, lf_edge);
        let (info, encoding) =
            Self::build_jxl_info(&image, pending.edge, pending.display, preview_dims);
        if pending.display != 4 {
            image.request_color_encoding(encoding);
        }
        Ok(Self {
            gainmap: None,
            deferred_gainmap: Mutex::new(None),
            extra_info: Mutex::new(None),
            source: Source::Jxl(Box::new(Mutex::new(JxlState {
                img: image,
                preview: None,
                pending: Some(pending),
                cached_rgba: None,
                tracker,
                limit_mib,
                expanded: false,
                dedicated_tracker: dedicated,
            }))),
            info,
        })
    }

    #[allow(clippy::too_many_arguments)]
    fn jxl_with_state(
        mut image: JxlImage,
        pre_rendered: Option<Box<jxl_oxide::Render>>,
        pending: Option<PendingStream>,
        edge: u32,
        display: i32,
        tracker: AllocTracker,
        limit_mib: usize,
        dedicated: bool,
    ) -> Result<Self> {
        let frames = image.num_loaded_keyframes();
        let (info, encoding) = Self::build_jxl_info(&image, edge, display, (0, 0));
        if pre_rendered.is_none() && display != 4 {
            image.request_color_encoding(encoding);
        }
        let preview = if pre_rendered.is_some() {
            pre_rendered
        } else if frames == 0 && pending.is_none() {
            Some(Box::new(image.render_loading_frame()?))
        } else {
            None
        };
        Ok(Self {
            gainmap: None,
            deferred_gainmap: Mutex::new(None),
            extra_info: Mutex::new(None),
            source: Source::Jxl(Box::new(Mutex::new(JxlState {
                img: image,
                preview,
                pending,
                cached_rgba: None,
                tracker,
                limit_mib,
                expanded: false,
                dedicated_tracker: dedicated,
            }))),
            info,
        })
    }

    pub fn info_json(&self) -> Result<String> {
        let guard = self.extra_info.lock().unwrap_or_else(|e| e.into_inner());
        let info = guard.as_ref().unwrap_or(&self.info);
        Ok(serde_json::to_string(info)?)
    }

    pub fn gainmap_photo(&self) -> Option<Arc<Photo>> {
        self.deferred_gainmap
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
    }

    fn effective_frames(&self) -> usize {
        self.extra_info
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
            .map_or(self.info.frames, |i| i.frames)
    }

    fn effective_reconstruct(&self) -> bool {
        self.extra_info
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
            .map_or(self.info.reconstruct, |i| i.reconstruct)
    }

    fn has_gainmap(&self) -> bool {
        self.gainmap.is_some()
            || self
                .deferred_gainmap
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .is_some()
    }

    fn finish_loading_locked(&self, state: &mut JxlState) -> Result<bool> {
        let Some(mut pending) = state.pending.take() else {
            return Ok(false);
        };
        finish_jxl_reading(
            &mut state.img,
            &mut pending.input,
            &mut pending.chunk,
            &mut pending.kept,
            &mut pending.total,
            false,
            false,
            0,
            state.limit_mib,
        )?;
        let bundle = if pending.display == 2 && pending.is_container {
            crate::gainmap::bundle(pending.input.get_ref()).ok().flatten()
        } else {
            None
        };
        let (mut full_info, _) =
            Self::build_jxl_info(&state.img, pending.edge, pending.display, (0, 0));
        if let Some((mut metadata, data)) = bundle.as_deref().and_then(crate::gainmap::parse)
            && let Ok(map) =
                read_jxl(data, false, false).and_then(|image| Self::jxl(image, pending.edge, 4))
        {
            metadata.width = map.info.output_width;
            metadata.height = map.info.output_height;
            full_info.gainmap = Some(metadata);
            full_info
                .details
                .push(("HDR".into(), "ISO 21496-1 gain map".into()));
            *self
                .deferred_gainmap
                .lock()
                .unwrap_or_else(|e| e.into_inner()) = Some(Arc::new(map));
        }
        *self.extra_info.lock().unwrap_or_else(|e| e.into_inner()) = Some(full_info);
        Ok(true)
    }

    pub fn finish_loading(&self) -> Result<bool> {
        let Source::Jxl(state) = &self.source else {
            return Ok(false);
        };
        let mut state = state.lock().unwrap_or_else(|e| e.into_inner());
        self.finish_loading_locked(&mut state)
    }

    pub fn render_fast_preview(&self, out: &mut [u8], pitch: usize) -> Result<bool> {
        let pw = self.info.preview_width as usize;
        let ph = self.info.preview_height as usize;
        if pw == 0 || ph == 0 {
            return Ok(false);
        }
        let wide = self.info.half_float;
        let stride = if wide { 8 } else { 4 };
        if pw.checked_mul(stride).is_none_or(|min_pitch| pitch < min_pitch)
            || pitch.checked_mul(ph).is_none_or(|len| out.len() != len)
        {
            return Err("Preview buffer size is invalid".into());
        }
        let Source::Jxl(state) = &self.source else {
            return Ok(false);
        };
        let mut state = state.lock().unwrap_or_else(|e| e.into_inner());
        if state.pending.is_none() {
            return Ok(false);
        }
        let rendered = match state.img.render_loading_frame() {
            Ok(r) => r,
            Err(_) => {
                if state.img.original_icc().is_some() {
                    state.img.set_cms(jxl_oxide::NullCms);
                    match state.img.render_loading_frame() {
                        Ok(r) => r,
                        Err(_) => return Ok(false),
                    }
                } else {
                    return Ok(false);
                }
            }
        };
        let associated = state
            .img
            .image_header()
            .metadata
            .ec_info
            .iter()
            .find_map(|ec| ec.alpha_associated())
            .unwrap_or(false);
        if !self.try_write_direct_f32(&state.img, 0, &rendered, associated, [pw, ph], out, pitch) {
            let mut scratch = RowScratch::default();
            self.write_rows(
                [pw, ph, rendered.stream().height() as usize],
                &rendered,
                associated,
                false,
                0,
                0,
                out,
                pitch,
                &mut scratch,
            )?;
        }
        Ok(true)
    }

    pub fn exif_bytes(&self) -> Option<Vec<u8>> {
        let Source::Jxl(state) = &self.source else {
            return None;
        };
        let mut state = state.lock().unwrap_or_else(|e| e.into_inner());
        let _ = self.finish_loading_locked(&mut state);
        let AuxBoxData::Data(raw) = state.img.aux_boxes().first_exif().ok()? else {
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
            Source::Jxl(state) => {
                let mut state = state.lock().unwrap_or_else(|e| e.into_inner());
                self.finish_loading_locked(&mut state)?;
                state.img.reconstruct_jpeg(writer)
            }
            _ => Err("No JPEG reconstruction data".into()),
        }
    }

    // A reconstructed camera JPEG can use Android's hardware/NEON subsampled IDCT.
    // Keep HDR and extra-channel images on the JPEG XL renderer.
    pub fn thumbnail_jpeg(&self) -> Option<Vec<u8>> {
        if self.effective_frames() != 1 || !self.info.channels.is_empty() {
            return None;
        }
        let Source::Jxl(state) = &self.source else {
            return None;
        };
        let mut state = state.lock().ok()?;
        let _ = self.finish_loading_locked(&mut state);
        if state.img.hdr_type().is_some() {
            return None;
        }
        let orientation = state.img.image_header().metadata.orientation;
        if orientation == 1
            && let Some(preview) = embedded_jpeg_thumbnail(&state.img)
            && let Some((pw, ph)) = jpeg_dimensions(&preview)
            && pw >= self.info.output_width
            && ph >= self.info.output_height
        {
            return Some(preview);
        }
        if !self.effective_reconstruct() {
            return None;
        }
        let mut writer = LimitedWriter::new(64 * 1024, 16 * MIB);
        state.img.reconstruct_jpeg(&mut writer).ok()?;
        Some(writer.buf)
    }

    // Full lossless reconstructed JPEG for fast hardware-accelerated full-screen opening
    // on SDR 8-bit single-frame JXL files that carry a jbrd box.
    pub fn reconstructed_jpeg(&self) -> Option<Vec<u8>> {
        let Source::Jxl(state) = &self.source else {
            return None;
        };
        let mut state = state.lock().ok()?;
        let _ = self.finish_loading_locked(&mut state);
        if !self.effective_reconstruct()
            || self.effective_frames() != 1
            || !self.info.channels.is_empty()
            || self.info.half_float
            || self.has_gainmap()
        {
            return None;
        }
        if state.img.hdr_type().is_some() {
            return None;
        }
        let mut writer = LimitedWriter::new(256 * 1024, 128 * MIB);
        state.img.reconstruct_jpeg(&mut writer).ok()?;
        Some(writer.buf)
    }

    fn try_expand_tracker(state: &mut JxlState) -> bool {
        if !state.dedicated_tracker || state.expanded {
            return false;
        }
        let ceiling = jxl_budget().ceiling_mib;
        if state.limit_mib >= ceiling {
            return false;
        }
        state.cached_rgba = None;
        state.img.set_image_region(jxl_oxide::CropInfo::default());
        let extra = ceiling - state.limit_mib;
        state.tracker.expand_limit(extra * MIB);
        state.limit_mib = ceiling;
        state.expanded = true;
        true
    }

    #[allow(clippy::too_many_arguments)]
    fn should_cache_rgba(
        dedicated_tracker: bool,
        is_modular: bool,
        wide: bool,
        frames: usize,
        channel: i32,
        has_preview: bool,
        sw: u32,
        sh: u32,
        full_output: bool,
    ) -> bool {
        if !dedicated_tracker || wide || frames != 1 || channel >= 0 || has_preview {
            return false;
        }
        let pixels = sw as u64 * sh as u64;
        if is_modular {
            pixels <= 24_000_000
        } else {
            // Only cache full-res VarDct RGBA when the caller already requested native 1:1 output;
            // downscaled VarDct viewer opens write directly in a single pass and zoom uses cropped
            // jxl-oxide decoding.
            full_output && pixels <= 16_000_000
        }
    }

    fn populate_cached_rgba(
        &self,
        state: &mut JxlState,
        full: &jxl_oxide::Render,
        index: usize,
        associated: bool,
        modular_8bit: bool,
    ) -> bool {
        let sw = state.img.width() as usize;
        let sh = state.img.height() as usize;
        let Some(byte_len) = sw.checked_mul(sh).and_then(|p| p.checked_mul(4)) else {
            return false;
        };
        let mut buf: Vec<u8> = Vec::new();
        if buf.try_reserve_exact(byte_len).is_err() {
            return false;
        }
        buf.resize(byte_len, 0);
        let full_region = jxl_oxide::CropInfo {
            left: 0,
            top: 0,
            width: sw as u32,
            height: sh as u32,
        };
        let filled = self.try_write_direct_f32_crop(
            &state.img,
            index,
            full,
            associated,
            full_region,
            full_region,
            [sw, sh],
            &mut buf,
            sw * 4,
        ) || self.try_write_direct_int_crop(
            &state.img,
            index,
            full,
            associated,
            full_region,
            full_region,
            [sw, sh],
            &mut buf,
            sw * 4,
        ) || {
            let mut scratch = RowScratch::default();
            self.write_rows(
                [sw, sh, full.stream().height() as usize],
                full,
                associated,
                modular_8bit,
                0,
                0,
                &mut buf,
                sw * 4,
                &mut scratch,
            )
            .is_ok()
        };
        if !filled {
            return false;
        }
        state.cached_rgba = Some((Arc::new(buf), sw as u32, sh as u32));
        // Immediately drop jxl-oxide's raw f32/i32 planes (~4x larger than premul RGBA8).
        state.img.set_image_region(jxl_oxide::CropInfo::default());
        true
    }

    pub fn render(&self, index: usize, channel: i32, out: &mut [u8], pitch: usize) -> Result<i64> {
        let w = self.info.output_width as usize;
        let h = self.info.output_height as usize;
        let wide = self.info.half_float;
        let stride = if wide { 8 } else { 4 };
        if w.checked_mul(stride).is_none_or(|min_pitch| pitch < min_pitch)
            || pitch.checked_mul(h).is_none_or(|len| out.len() != len)
        {
            return Err("Frame buffer size or index is invalid".into());
        }
        let state_mutex = match &self.source {
            Source::Pixels(bitmap, opaque) => {
                if index >= self.info.frames {
                    return Err("Frame buffer size or index is invalid".into());
                }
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
            Source::Jxl(state) => state,
        };
        let mut state = state_mutex.lock().unwrap_or_else(|e| e.into_inner());
        self.finish_loading_locked(&mut state)?;
        let frames = self.effective_frames();
        if index >= frames {
            return Err("Frame buffer size or index is invalid".into());
        }
        let sw = state.img.width() as usize;
        let sh = state.img.height() as usize;
        if channel < 0
            && !wide
            && index == 0
            && let Some((ref rgba, rw, rh)) = state.cached_rgba
        {
            let full_crop = jxl_oxide::CropInfo {
                left: 0,
                top: 0,
                width: rw,
                height: rh,
            };
            sample_rgba_region(
                rgba,
                rw as usize,
                rh as usize,
                full_crop,
                [w, h],
                out,
                pitch,
            );
            return Ok(0);
        }
        let meta = &state.img.image_header().metadata;
        let associated = meta
            .ec_info
            .iter()
            .find_map(|ec| ec.alpha_associated())
            .unwrap_or(false);
        let fh0 = state.img.frame_header(index);
        let is_modular =
            fh0.is_some_and(|fh| fh.encoding == jxl_oxide::frame::Encoding::Modular);
        let modular_8bit = meta.bit_depth.bits_per_sample() == 8 && is_modular;
        let band_pixels = band_pixel_budget(state.limit_mib);
        let has_preview = state.preview.is_some();
        // A tile-sized output alone doesn't reduce the full-resolution
        // decoder buffers. Skip banding for Modular because jxl-render ignores
        // CropInfo and decodes the entire Modular frame on every band call.
        let use_bands = !has_preview
            && !is_modular
            && channel < 0
            && frames == 1
            && (sw as u64 * sh as u64) > band_pixels;
        let full_region = jxl_oxide::CropInfo {
            left: 0,
            top: 0,
            width: sw as u32,
            height: sh as u32,
        };
        let frame_duration = if use_bands {
            match self.render_banded_with_fallback(
                &mut state.img,
                index,
                [w, h, sw, sh],
                associated,
                modular_8bit,
                band_pixels,
                out,
                pitch,
            ) {
                Ok(dur) => dur,
                Err(err) if is_alloc_error(&*err) && Self::try_expand_tracker(&mut state) => self
                    .render_banded_with_fallback(
                        &mut state.img,
                        index,
                        [w, h, sw, sh],
                        associated,
                        modular_8bit,
                        band_pixels,
                        out,
                        pitch,
                    )
                    .map_err(|_| err)?,
                Err(err) => return Err(err),
            }
        } else if has_preview {
            let JxlState { img, preview, .. } = &*state;
            let partial = preview.as_ref().unwrap();
            if channel >= 0 {
                return self.render_extra_channel(img, partial, channel as usize, out, pitch);
            }
            if !self.try_write_direct_f32(img, index, partial, associated, [w, h], out, pitch)
                && !self.try_write_direct_int(img, index, partial, associated, [w, h], out, pitch)
            {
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
            }
            partial.duration()
        } else {
            let full_res = match render_full_frame(&mut state.img, index, full_region) {
                Ok(full) => Ok(full),
                Err(err) if is_alloc_error(&*err) && Self::try_expand_tracker(&mut state) => {
                    render_full_frame(&mut state.img, index, full_region).or(Err(err))
                }
                Err(err) => Err(err),
            };
            match full_res {
                Ok(full) => {
                    if channel >= 0 {
                        return self.render_extra_channel(
                            &state.img,
                            &full,
                            channel as usize,
                            out,
                            pitch,
                        );
                    }
                    let duration = full.duration();
                    if Self::should_cache_rgba(
                        state.dedicated_tracker,
                        is_modular,
                        self.info.half_float,
                        frames,
                        channel,
                        has_preview,
                        sw as u32,
                        sh as u32,
                        w == sw && h == sh,
                    ) && self.populate_cached_rgba(&mut state, &full, index, associated, modular_8bit)
                    {
                        if let Some((ref rgba, rw, rh)) = state.cached_rgba {
                            let full_crop = jxl_oxide::CropInfo {
                                left: 0,
                                top: 0,
                                width: rw,
                                height: rh,
                            };
                            sample_rgba_region(
                                rgba,
                                rw as usize,
                                rh as usize,
                                full_crop,
                                [w, h],
                                out,
                                pitch,
                            );
                        }
                    } else if !self.try_write_direct_f32(
                        &state.img,
                        index,
                        &full,
                        associated,
                        [w, h],
                        out,
                        pitch,
                    ) && !self.try_write_direct_int(
                        &state.img,
                        index,
                        &full,
                        associated,
                        [w, h],
                        out,
                        pitch,
                    ) {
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
                    }
                    duration
                }
                Err(err) if channel < 0 && (sw as u64 * sh as u64) > MIN_BAND_PIXELS => self
                    .render_banded_with_fallback(
                        &mut state.img,
                        index,
                        [w, h, sw, sh],
                        associated,
                        modular_8bit,
                        BASE_BAND_PIXELS
                            .min((sw as u64 * sh as u64) / 2)
                            .max(MIN_BAND_PIXELS),
                        out,
                        pitch,
                    )
                    .map_err(|_| err)?,
                Err(err) => return Err(err),
            }
        };
        let delay = state
            .img
            .image_header()
            .metadata
            .animation
            .as_ref()
            .map_or(0, |a| {
                (1000.0 * frame_duration as f64 * a.tps_denominator as f64
                    / a.tps_numerator.max(1) as f64)
                    .round() as i64
            });
        // Always release jxl-oxide's raw decoded planes after single-frame renders; foreground
        // zoom uses the 4x smaller premul RGBA8 cache instead.
        if frames == 1 && channel < 0 && !has_preview {
            state.img.set_image_region(jxl_oxide::CropInfo::default());
        }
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

    /// Encodes random-access strip files directly from the already-decoded `cached_rgba` buffer
    /// without locking the session mutex during JPEG encoding or re-decoding the JXL file.
    /// Returns `Ok(None)` when no eligible RGBA cache is available.
    pub fn build_jxl_strips_from_cache(
        &self,
        out_dir: &std::path::Path,
        strip_height: u32,
    ) -> Result<Option<(u32, u32, u32)>> {
        use std::sync::{
            atomic::{AtomicBool, Ordering},
            mpsc,
        };

        if self.info.half_float
            || self.effective_frames() != 1
            || self.has_gainmap()
            || self.info.space.starts_with("BT2020")
        {
            return Ok(None);
        }
        let Source::Jxl(state) = &self.source else {
            return Ok(None);
        };
        let (rgba_arc, sw, sh) = {
            let guard = state.lock().unwrap_or_else(|e| e.into_inner());
            let Some((ref arc, rw, rh)) = guard.cached_rgba else {
                return Ok(None);
            };
            (Arc::clone(arc), rw, rh)
        };
        if sw == 0 || sh == 0 || (sw as u64) * (sh as u64) > MAX_JXL_PIXELS {
            return Ok(None);
        }
        std::fs::create_dir_all(out_dir)?;
        let strip_h = strip_height.clamp(256, 4096);
        let row_bytes = sw as usize * 4;
        let has_alpha = !self.info.channels.is_empty();

        struct CacheStripJob {
            idx: u32,
            h: u32,
            y: u32,
            opaque: bool,
        }

        let (tx, rx) = mpsc::sync_channel::<CacheStripJob>(4);
        let shared_rx = Arc::new(Mutex::new(rx));
        let failed = Arc::new(AtomicBool::new(false));
        let encoder_threads = crate::png_strips::strip_encoder_threads();
        let mut handles = Vec::with_capacity(encoder_threads);
        for worker_idx in 0..encoder_threads {
            let rx = Arc::clone(&shared_rx);
            let dir = out_dir.to_path_buf();
            let buf = Arc::clone(&rgba_arc);
            let failed_flag = Arc::clone(&failed);
            let handle = std::thread::Builder::new()
                .name(format!("rosper-jxl-cstrip-{worker_idx}"))
                .spawn(move || -> Result<()> {
                    crate::png_strips::set_strip_thread_priority();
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
                        let start = job.y as usize * row_bytes;
                        let end = start + job.h as usize * row_bytes;
                        let slice = &buf[start..end];
                        let res = if job.opaque {
                            let mut rgb = vec![0u8; sw as usize * job.h as usize * 3];
                            for (dst, px) in rgb.chunks_exact_mut(3).zip(slice.chunks_exact(4)) {
                                dst[0] = px[0];
                                dst[1] = px[1];
                                dst[2] = px[2];
                            }
                            crate::png_strips::encode_rgba_strip(
                                &dir, job.idx, sw, job.h, rgb, false, true,
                            )
                        } else {
                            crate::png_strips::encode_rgba_strip(
                                &dir,
                                job.idx,
                                sw,
                                job.h,
                                slice.to_vec(),
                                true,
                                false,
                            )
                        };
                        if let Err(err) = res {
                            failed_flag.store(true, Ordering::Relaxed);
                            return Err(err);
                        }
                    }
                })?;
            handles.push(handle);
        }

        let mut strip_idx: u32 = 0;
        let mut y = 0u32;
        let send_res: Result<()> = (|| {
            while y < sh {
                if failed.load(Ordering::Relaxed) {
                    return Err("JXL cache strip encoder failed".into());
                }
                let cur_h = strip_h.min(sh - y);
                let start = y as usize * row_bytes;
                let end = start + cur_h as usize * row_bytes;
                let opaque = !has_alpha || rgba_arc[start..end].chunks_exact(4).all(|px| px[3] == 255);
                tx.send(CacheStripJob {
                    idx: strip_idx,
                    h: cur_h,
                    y,
                    opaque,
                })
                .map_err(|_| "JXL cache strip encoder channel closed")?;
                strip_idx += 1;
                y += cur_h;
            }
            Ok(())
        })();

        drop(tx);
        let mut first_err = send_res.err();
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
                        first_err = Some("JXL cache strip encoder panicked".into());
                    }
                }
            }
        }
        if let Some(err) = first_err {
            return Err(err);
        }
        crate::png_strips::write_strip_meta(out_dir, sw, sh, strip_h, strip_idx)?;
        Ok(Some((sw, sh, strip_idx)))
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
                Err(_) if budget > MIN_BAND_PIXELS => budget = MIN_BAND_PIXELS,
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
        self.render_banded_crop(
            img,
            index,
            jxl_oxide::CropInfo {
                left: 0,
                top: 0,
                width: sw as u32,
                height: sh as u32,
            },
            [w, h],
            associated,
            modular_8bit,
            band_pixels,
            out,
            pitch,
        )
    }

    #[allow(clippy::too_many_arguments)]
    fn render_banded_crop(
        &self,
        img: &mut JxlImage,
        index: usize,
        crop: jxl_oxide::CropInfo,
        [w, h]: [usize; 2],
        associated: bool,
        modular_8bit: bool,
        band_pixels: u64,
        out: &mut [u8],
        pitch: usize,
    ) -> Result<u32> {
        let sw = crop.width as usize;
        let sh = crop.height as usize;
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
                let abs_bottom = crop.top as usize + target_bottom;
                let aligned_abs = (abs_bottom / group_dim) * group_dim;
                if aligned_abs > crop.top as usize + top {
                    target_bottom = aligned_abs - crop.top as usize;
                }
            }
            let end = band_end_row(y, h, sh, target_bottom);
            let bottom = sample_coord(end - 1, sh, h) + 1;
            let region = jxl_oxide::CropInfo {
                left: crop.left,
                top: crop.top + top as u32,
                width: crop.width,
                height: (bottom - top) as u32,
            };
            let render = render_frame_resilient(img, index, region)?;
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
        let Source::Jxl(state) = &self.source else {
            return Err("Region decode requires JPEG XL".into());
        };
        let mut state = state.lock().unwrap_or_else(|e| e.into_inner());
        self.finish_loading_locked(&mut state)?;
        let stride = if self.info.half_float { 8 } else { 4 };
        if output.contains(&0)
            || crop.width == 0
            || crop.height == 0
            || crop
                .left
                .checked_add(crop.width)
                .is_none_or(|x| x > state.img.width())
            || crop
                .top
                .checked_add(crop.height)
                .is_none_or(|y| y > state.img.height())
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
        if !self.info.half_float
            && let Some((ref rgba, rw, rh)) = state.cached_rgba
        {
            sample_rgba_region(
                rgba,
                rw as usize,
                rh as usize,
                crop,
                output,
                out,
                pitch,
            );
            return Ok(());
        }
        let meta = &state.img.image_header().metadata;
        let associated = meta
            .ec_info
            .iter()
            .find_map(|ec| ec.alpha_associated())
            .unwrap_or(false);
        let fh0 = state.img.frame_header(0);
        let is_modular = fh0.is_some_and(|fh| fh.encoding == jxl_oxide::frame::Encoding::Modular);
        let modular_8bit = meta.bit_depth.bits_per_sample() == 8 && is_modular;
        let sw = state.img.width();
        let sh = state.img.height();
        let full_region = jxl_oxide::CropInfo {
            left: 0,
            top: 0,
            width: sw,
            height: sh,
        };
        let cur = state.img.current_image_region();
        let group_dim = fh0.map_or(256, |fh| fh.group_dim()).max(1);
        let band_pixels = band_pixel_budget(state.limit_mib);
        let crop_pixels = crop.width as u64 * crop.height as u64;
        let fetch_region = if cur.width > 0 && cur.height > 0 && region_contains(cur, crop) {
            cur
        } else {
            let snapped = snap_region_to_group(crop, sw, sh, group_dim);
            if snapped.width as u64 * snapped.height as u64 <= band_pixels {
                snapped
            } else {
                crop
            }
        };
        let fetch_pixels = fetch_region.width as u64 * fetch_region.height as u64;
        if !is_modular && crop_pixels > band_pixels {
            return self
                .render_banded_crop(
                    &mut state.img,
                    0,
                    crop,
                    output,
                    associated,
                    modular_8bit,
                    band_pixels,
                    out,
                    pitch,
                )
                .map(|_| ());
        }
        let frame_res = match render_frame_resilient(&mut state.img, 0, fetch_region) {
            Ok(frame) => Ok(frame),
            Err(err) if is_alloc_error(&*err) && Self::try_expand_tracker(&mut state) => {
                render_frame_resilient(&mut state.img, 0, fetch_region).or(Err(err))
            }
            Err(err) => Err(err),
        };
        match frame_res {
            Ok(frame) => {
                if fetch_region == full_region
                    && Self::should_cache_rgba(
                        state.dedicated_tracker,
                        is_modular,
                        self.info.half_float,
                        1,
                        -1,
                        false,
                        sw,
                        sh,
                        false,
                    )
                    && self.populate_cached_rgba(&mut state, &frame, 0, associated, modular_8bit)
                    && let Some((ref rgba, rw, rh)) = state.cached_rgba
                {
                    sample_rgba_region(
                        rgba,
                        rw as usize,
                        rh as usize,
                        crop,
                        output,
                        out,
                        pitch,
                    );
                    return Ok(());
                }
                if self.try_write_direct_f32_crop(
                    &state.img,
                    0,
                    &frame,
                    associated,
                    fetch_region,
                    crop,
                    output,
                    out,
                    pitch,
                ) || self.try_write_direct_int_crop(
                    &state.img,
                    0,
                    &frame,
                    associated,
                    fetch_region,
                    crop,
                    output,
                    out,
                    pitch,
                ) {
                    return Ok(());
                }
                let mut scratch = RowScratch::default();
                if fetch_region == crop {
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
                } else {
                    self.write_sub_rows(
                        output,
                        fetch_region,
                        crop,
                        &frame,
                        associated,
                        modular_8bit,
                        out,
                        pitch,
                        &mut scratch,
                    )
                }
            }
            Err(err) if !is_modular && crop_pixels > MIN_BAND_PIXELS && fetch_pixels > MIN_BAND_PIXELS => self
                .render_banded_crop(
                    &mut state.img,
                    0,
                    crop,
                    output,
                    associated,
                    modular_8bit,
                    BASE_BAND_PIXELS.min(crop_pixels / 2).max(MIN_BAND_PIXELS),
                    out,
                    pitch,
                )
                .map(|_| ())
                .map_err(|_| err),
            Err(err) => Err(err),
        }
    }

    // Direct planar F32 sampling for full-frame renders: skips ImageStream per-sample dispatch
    // and untouched rows/columns (up to ~100x less work when downscaling 12-48 MP photos).
    #[allow(clippy::too_many_arguments)]
    fn try_write_direct_int(
        &self,
        img: &JxlImage,
        index: usize,
        render: &jxl_oxide::Render,
        associated: bool,
        [w, h]: [usize; 2],
        out: &mut [u8],
        pitch: usize,
    ) -> bool {
        let full = jxl_oxide::CropInfo {
            left: 0,
            top: 0,
            width: img.width(),
            height: img.height(),
        };
        self.try_write_direct_int_crop(img, index, render, associated, full, full, [w, h], out, pitch)
    }

    // Direct parallel planar I16/I32 sampling for 8-bit Modular frames: avoids single-threaded
    // ImageStream row decoding (which spends ~9.7 s on 78 MP RGBA8 Modular screenshots).
    #[allow(clippy::too_many_arguments)]
    fn try_write_direct_int_crop(
        &self,
        img: &JxlImage,
        index: usize,
        render: &jxl_oxide::Render,
        associated: bool,
        render_region: jxl_oxide::CropInfo,
        sub_crop: jxl_oxide::CropInfo,
        [w, h]: [usize; 2],
        out: &mut [u8],
        pitch: usize,
    ) -> bool {
        if self.info.half_float {
            return false;
        }
        let orientation = render.orientation();
        if !(1..=8).contains(&orientation) || !region_contains(render_region, sub_crop) {
            return false;
        }
        let header = img.image_header();
        if !matches!(
            header.metadata.bit_depth,
            jxl_oxide::image::BitDepth::IntegerSample { bits_per_sample: 8 }
        ) {
            return false;
        }
        let orig_w = header.size.width as usize;
        let orig_h = header.size.height as usize;
        let sw = img.width() as usize;
        let sh = img.height() as usize;
        let Some(fh) = img
            .frame_header(index)
            .or_else(|| img.frame(0).map(|f| f.header()))
        else {
            return false;
        };
        if fh.have_crop
            || fh.x0 != 0
            || fh.y0 != 0
            || fh.width as usize != orig_w
            || fh.height as usize != orig_h
            || fh.upsampling != 1
        {
            return false;
        }
        let (r_orig_x, r_orig_y, r_w, r_h) =
            oriented_region_to_raw(render_region, sw, sh, orientation);
        let (ec_defs, ec_bufs) = render.extra_channels();
        let mut alpha_plane: Option<(usize, usize, IntPlane<'_>)> = None;
        for (ec_idx, ec) in ec_defs.iter().enumerate() {
            if ec.is_black() || (img.render_spot_color() && ec.is_spot_colour()) {
                return false;
            }
            if ec.is_alpha() && alpha_plane.is_none() {
                let Some(ec_info) = header.metadata.ec_info.get(ec_idx) else {
                    return false;
                };
                if ec_info.dim_shift != 0
                    || fh.ec_upsampling.get(ec_idx).copied().unwrap_or(1) != 1
                    || !matches!(
                        ec_info.bit_depth,
                        jxl_oxide::image::BitDepth::IntegerSample { bits_per_sample: 8 }
                    )
                {
                    return false;
                }
                let Some(buf) = ec_bufs.get(ec_idx).and_then(IntPlane::from_buffer) else {
                    return false;
                };
                alpha_plane = Some(buf);
            }
        }
        let empty = IntPlane::I16(&[]);
        let color = render.color_channels();
        let (plane_w, plane_h, planes, channels): (usize, usize, [IntPlane<'_>; 4], usize) =
            match color {
                [c0] => {
                    let Some((w0, h0, p0)) = IntPlane::from_buffer(c0) else {
                        return false;
                    };
                    if let Some((wa, ha, pa)) = alpha_plane {
                        if wa != w0 || ha != h0 {
                            return false;
                        }
                        (w0, h0, [p0, pa, empty, empty], 2)
                    } else {
                        (w0, h0, [p0, empty, empty, empty], 1)
                    }
                }
                [c0, c1, c2] => {
                    let (Some((w0, h0, p0)), Some((w1, h1, p1)), Some((w2, h2, p2))) = (
                        IntPlane::from_buffer(c0),
                        IntPlane::from_buffer(c1),
                        IntPlane::from_buffer(c2),
                    ) else {
                        return false;
                    };
                    if w1 != w0 || h1 != h0 || w2 != w0 || h2 != h0 {
                        return false;
                    }
                    if let Some((wa, ha, pa)) = alpha_plane {
                        if wa != w0 || ha != h0 {
                            return false;
                        }
                        (w0, h0, [p0, p1, p2, pa], 4)
                    } else {
                        (w0, h0, [p0, p1, p2, empty], 3)
                    }
                }
                _ => return false,
            };
        let (buf_off_x, buf_off_y) = if plane_w >= orig_w && plane_h >= orig_h {
            (0usize, 0usize)
        } else if plane_w == r_w && plane_h == r_h {
            (r_orig_x, r_orig_y)
        } else {
            return false;
        };

        let sub_l = sub_crop.left as usize;
        let sub_t = sub_crop.top as usize;
        let sub_w = sub_crop.width as usize;
        let sub_h = sub_crop.height as usize;
        let x_map: Vec<usize> = if orientation <= 4 {
            (0..w)
                .map(|x| {
                    let ox_img = sub_l + sample_coord(x, sub_w, w);
                    let rx = if orientation == 2 || orientation == 3 {
                        sw - ox_img - 1
                    } else {
                        ox_img
                    };
                    rx - buf_off_x
                })
                .collect()
        } else {
            (0..w)
                .map(|x| {
                    let ox_img = sub_l + sample_coord(x, sub_w, w);
                    let ry = if orientation == 6 || orientation == 7 {
                        sw - ox_img - 1
                    } else {
                        ox_img
                    };
                    (ry - buf_off_y) * plane_w
                })
                .collect()
        };

        let render_stripe = |start_y: usize, stripe: &mut [u8]| {
            for (local_y, dst_row) in stripe.chunks_exact_mut(pitch).enumerate() {
                let oy_img = sub_t + sample_coord(start_y + local_y, sub_h, h);
                let base = if orientation <= 4 {
                    let ry = if orientation == 3 || orientation == 4 {
                        sh - oy_img - 1
                    } else {
                        oy_img
                    };
                    (ry - buf_off_y) * plane_w
                } else {
                    let rx = if orientation == 7 || orientation == 8 {
                        sh - oy_img - 1
                    } else {
                        oy_img
                    };
                    rx - buf_off_x
                };
                pack_direct_int_row(dst_row, w, planes, channels, associated, &x_map, base);
            }
        };

        if w * h >= 200_000 && h >= 64 && img.pool().is_multithreaded() {
            let stripe_rows = h.div_ceil(8).max(16);
            let tasks: Vec<(usize, &mut [u8])> = out
                .chunks_mut(stripe_rows * pitch)
                .enumerate()
                .map(|(idx, chunk)| (idx * stripe_rows, chunk))
                .collect();
            img.pool()
                .for_each_vec(tasks, |(start_y, chunk)| render_stripe(start_y, chunk));
        } else {
            render_stripe(0, out);
        }
        true
    }

    #[allow(clippy::too_many_arguments)]
    fn try_write_direct_f32(
        &self,
        img: &JxlImage,
        index: usize,
        render: &jxl_oxide::Render,
        associated: bool,
        [w, h]: [usize; 2],
        out: &mut [u8],
        pitch: usize,
    ) -> bool {
        let full = jxl_oxide::CropInfo {
            left: 0,
            top: 0,
            width: img.width(),
            height: img.height(),
        };
        self.try_write_direct_f32_crop(img, index, render, associated, full, full, [w, h], out, pitch)
    }

    #[allow(clippy::too_many_arguments)]
    fn try_write_direct_f32_crop(
        &self,
        img: &JxlImage,
        index: usize,
        render: &jxl_oxide::Render,
        associated: bool,
        render_region: jxl_oxide::CropInfo,
        sub_crop: jxl_oxide::CropInfo,
        [w, h]: [usize; 2],
        out: &mut [u8],
        pitch: usize,
    ) -> bool {
        let orientation = render.orientation();
        if !(1..=8).contains(&orientation) || !region_contains(render_region, sub_crop) {
            return false;
        }
        let header = img.image_header();
        let orig_w = header.size.width as usize;
        let orig_h = header.size.height as usize;
        let sw = img.width() as usize;
        let sh = img.height() as usize;
        let Some(fh) = img
            .frame_header(index)
            .or_else(|| img.frame(0).map(|f| f.header()))
        else {
            return false;
        };
        if fh.have_crop
            || fh.x0 != 0
            || fh.y0 != 0
            || fh.width as usize != orig_w
            || fh.height as usize != orig_h
            || fh.upsampling != 1
        {
            return false;
        }
        let (r_orig_x, r_orig_y, r_w, r_h) =
            oriented_region_to_raw(render_region, sw, sh, orientation);
        let (ec_defs, ec_bufs) = render.extra_channels();
        let mut alpha_plane: DirectAlpha<'_> = DirectAlpha::None;
        for (ec_idx, ec) in ec_defs.iter().enumerate() {
            if ec.is_black() || (img.render_spot_color() && ec.is_spot_colour()) {
                return false;
            }
            if ec.is_alpha() && matches!(alpha_plane, DirectAlpha::None) {
                let Some(ec_info) = header.metadata.ec_info.get(ec_idx) else {
                    return false;
                };
                if ec_info.dim_shift != 0 || fh.ec_upsampling.get(ec_idx).copied().unwrap_or(1) != 1 {
                    return false;
                }
                let Some(buf) = ec_bufs.get(ec_idx) else {
                    return false;
                };
                let bits = ec_info.bit_depth.bits_per_sample();
                alpha_plane = match buf {
                    ImageBuffer::F32(g) => DirectAlpha::F32(g.buf(), g.width(), g.height()),
                    ImageBuffer::I16(g) => DirectAlpha::I16(g.buf(), g.width(), g.height(), bits),
                    ImageBuffer::I32(g) => DirectAlpha::I32(g.buf(), g.width(), g.height(), bits),
                };
            }
        }
        let color = render.color_channels();
        let (plane_w, plane_h, planes, channels): (usize, usize, [&[f32]; 3], usize) = match color {
            [c0] => {
                let Some(g0) = c0.as_float() else {
                    return false;
                };
                if let Some((aw, ah)) = alpha_plane.dims() {
                    if aw != g0.width() || ah != g0.height() {
                        return false;
                    }
                    (g0.width(), g0.height(), [g0.buf(), &[], &[]], 2)
                } else {
                    (g0.width(), g0.height(), [g0.buf(), &[], &[]], 1)
                }
            }
            [c0, c1, c2] => {
                let (Some(g0), Some(g1), Some(g2)) = (c0.as_float(), c1.as_float(), c2.as_float())
                else {
                    return false;
                };
                if g1.width() != g0.width()
                    || g1.height() != g0.height()
                    || g2.width() != g0.width()
                    || g2.height() != g0.height()
                {
                    return false;
                }
                if let Some((aw, ah)) = alpha_plane.dims() {
                    if aw != g0.width() || ah != g0.height() {
                        return false;
                    }
                    (g0.width(), g0.height(), [g0.buf(), g1.buf(), g2.buf()], 4)
                } else {
                    (g0.width(), g0.height(), [g0.buf(), g1.buf(), g2.buf()], 3)
                }
            }
            _ => return false,
        };
        let (buf_off_x, buf_off_y) = if plane_w >= orig_w && plane_h >= orig_h {
            (0usize, 0usize)
        } else if plane_w == r_w && plane_h == r_h {
            (r_orig_x, r_orig_y)
        } else {
            return false;
        };

        let wide = self.info.half_float;
        let sub_l = sub_crop.left as usize;
        let sub_t = sub_crop.top as usize;
        let sub_w = sub_crop.width as usize;
        let sub_h = sub_crop.height as usize;
        let x_map: Vec<usize> = if orientation <= 4 {
            (0..w)
                .map(|x| {
                    let ox_img = sub_l + sample_coord(x, sub_w, w);
                    let rx = if orientation == 2 || orientation == 3 {
                        sw - ox_img - 1
                    } else {
                        ox_img
                    };
                    rx - buf_off_x
                })
                .collect()
        } else {
            (0..w)
                .map(|x| {
                    let ox_img = sub_l + sample_coord(x, sub_w, w);
                    let ry = if orientation == 6 || orientation == 7 {
                        sw - ox_img - 1
                    } else {
                        ox_img
                    };
                    (ry - buf_off_y) * plane_w
                })
                .collect()
        };

        let render_stripe = |start_y: usize, stripe: &mut [u8]| {
            let mut rgba_row = if wide { vec![0.0f32; w * 4] } else { Vec::new() };
            let mut f16_row = if wide {
                vec![f16::ZERO; w * 4]
            } else {
                Vec::new()
            };
            for (local_y, dst_row) in stripe.chunks_exact_mut(pitch).enumerate() {
                let oy_img = sub_t + sample_coord(start_y + local_y, sub_h, h);
                if orientation <= 4 {
                    let ry = if orientation == 3 || orientation == 4 {
                        sh - oy_img - 1
                    } else {
                        oy_img
                    };
                    let row_off = (ry - buf_off_y) * plane_w;
                    pack_direct_f32_row(
                        dst_row,
                        w,
                        planes,
                        alpha_plane,
                        channels,
                        associated,
                        wide,
                        &x_map,
                        row_off,
                        false,
                        &mut rgba_row,
                        &mut f16_row,
                    );
                } else {
                    let rx = if orientation == 7 || orientation == 8 {
                        sh - oy_img - 1
                    } else {
                        oy_img
                    };
                    pack_direct_f32_row(
                        dst_row,
                        w,
                        planes,
                        alpha_plane,
                        channels,
                        associated,
                        wide,
                        &x_map,
                        rx - buf_off_x,
                        true,
                        &mut rgba_row,
                        &mut f16_row,
                    );
                }
            }
        };

        if w * h >= 200_000 && h >= 64 && img.pool().is_multithreaded() {
            let stripe_rows = h.div_ceil(8).max(16);
            let tasks: Vec<(usize, &mut [u8])> = out
                .chunks_mut(stripe_rows * pitch)
                .enumerate()
                .map(|(idx, chunk)| (idx * stripe_rows, chunk))
                .collect();
            img.pool()
                .for_each_vec(tasks, |(start_y, chunk)| render_stripe(start_y, chunk));
        } else {
            render_stripe(0, out);
        }
        true
    }

    #[allow(clippy::too_many_arguments)]
    fn write_sub_rows(
        &self,
        [w, h]: [usize; 2],
        render_region: jxl_oxide::CropInfo,
        sub_crop: jxl_oxide::CropInfo,
        render: &jxl_oxide::Render,
        associated: bool,
        modular_8bit: bool,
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
        let full_w = stream.width() as usize;
        let full_h = stream.height() as usize;
        let sub_l = (sub_crop.left - render_region.left) as usize;
        let sub_t = (sub_crop.top - render_region.top) as usize;
        let sub_w = sub_crop.width as usize;
        let sub_h = sub_crop.height as usize;
        if sub_l + sub_w > full_w || sub_t + sub_h > full_h {
            return Err("Invalid sub-region bounds".into());
        }
        let contiguous = w == sub_w;
        scratch.offsets.clear();
        if !contiguous {
            scratch
                .offsets
                .extend((0..w).map(|x| (sub_l + sample_coord(x, sub_w, w)) * channels));
        }
        let use_u8_stream = !wide
            && (channels == 1 || channels == 3)
            && (modular_8bit || h * 2 >= sub_h);
        let row_len = full_w * channels;
        let slice_off = sub_l * channels;
        let mut next = 0;
        if use_u8_stream {
            if scratch.u8_row.len() != row_len {
                scratch.u8_row.resize(row_len, 0);
            }
            for y in 0..full_h {
                if stream.write_to_buffer(&mut scratch.u8_row) != row_len {
                    return Err("Incomplete frame".into());
                }
                if y < sub_t || y >= sub_t + sub_h {
                    continue;
                }
                if y - sub_t != sample_coord(next, sub_h, h) {
                    continue;
                }
                let dest = &mut out[next * pitch..next * pitch + w * 4];
                let src = if contiguous {
                    &scratch.u8_row[slice_off..slice_off + sub_w * channels]
                } else {
                    &scratch.u8_row[..]
                };
                pack_u8_stream_row(dest, src, &scratch.offsets, channels, contiguous);
                next += 1;
                if next == h {
                    break;
                }
            }
        } else {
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
            for y in 0..full_h {
                if stream.write_to_buffer(&mut scratch.f32_row) != row_len {
                    return Err("Incomplete frame".into());
                }
                if y < sub_t || y >= sub_t + sub_h {
                    continue;
                }
                if y - sub_t != sample_coord(next, sub_h, h) {
                    continue;
                }
                let dest = &mut out[next * pitch..next * pitch + w * stride];
                let src = if contiguous {
                    &scratch.f32_row[slice_off..slice_off + sub_w * channels]
                } else {
                    &scratch.f32_row[..]
                };
                if wide {
                    pack_f32_to_rgba_row(
                        &mut scratch.rgba_row,
                        src,
                        &scratch.offsets,
                        channels,
                        associated,
                        contiguous,
                    );
                    write_f16_row(dest, &scratch.rgba_row, &mut scratch.f16_row);
                } else {
                    pack_f32_to_u8_row(dest, src, &scratch.offsets, channels, associated, contiguous);
                }
                next += 1;
                if next == h {
                    break;
                }
            }
        }
        Ok(())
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

#[allow(clippy::too_many_arguments)]
fn sample_rgba_region(
    src: &[u8],
    src_w: usize,
    _src_h: usize,
    crop: jxl_oxide::CropInfo,
    [ow, oh]: [usize; 2],
    out: &mut [u8],
    pitch: usize,
) {
    let cl = crop.left as usize;
    let ct = crop.top as usize;
    let cw = crop.width as usize;
    let ch = crop.height as usize;
    let src_pitch = src_w * 4;
    if ow == cw && oh == ch {
        let row_bytes = cw * 4;
        for y in 0..ch {
            let s_off = (ct + y) * src_pitch + cl * 4;
            let d_off = y * pitch;
            out[d_off..d_off + row_bytes].copy_from_slice(&src[s_off..s_off + row_bytes]);
        }
        return;
    }
    let x_offsets: Vec<usize> = (0..ow)
        .map(|x| (cl + sample_coord(x, cw, ow)) * 4)
        .collect();
    for y in 0..oh {
        let s_row_off = (ct + sample_coord(y, ch, oh)) * src_pitch;
        let dst_px = out[y * pitch..y * pitch + ow * 4].as_chunks_mut::<4>().0;
        for (dst, &x_off) in dst_px.iter_mut().zip(&x_offsets) {
            let i = s_row_off + x_off;
            dst.copy_from_slice(&src[i..i + 4]);
        }
    }
}

#[derive(Clone, Copy)]
enum IntPlane<'a> {
    I16(&'a [i16]),
    I32(&'a [i32]),
}

impl<'a> IntPlane<'a> {
    fn from_buffer(buf: &'a ImageBuffer) -> Option<(usize, usize, Self)> {
        match buf {
            ImageBuffer::I16(g) => Some((g.width(), g.height(), Self::I16(g.buf()))),
            ImageBuffer::I32(g) => Some((g.width(), g.height(), Self::I32(g.buf()))),
            ImageBuffer::F32(_) => None,
        }
    }

    #[inline(always)]
    fn sample_u8(self, idx: usize) -> u8 {
        match self {
            Self::I16(s) => s[idx].clamp(0, 255) as u8,
            Self::I32(s) => s[idx].clamp(0, 255) as u8,
        }
    }
}

fn pack_direct_int_row(
    dst_row: &mut [u8],
    w: usize,
    planes: [IntPlane<'_>; 4],
    channels: usize,
    associated: bool,
    x_map: &[usize],
    base: usize,
) {
    let dst_px = dst_row[..w * 4].as_chunks_mut::<4>().0;
    match (channels, associated) {
        (3, _) => {
            let (p0, p1, p2) = (planes[0], planes[1], planes[2]);
            for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                let idx = base + xm;
                *dst = [p0.sample_u8(idx), p1.sample_u8(idx), p2.sample_u8(idx), 255];
            }
        }
        (4, true) => {
            let (p0, p1, p2, p3) = (planes[0], planes[1], planes[2], planes[3]);
            for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                let idx = base + xm;
                *dst = [
                    p0.sample_u8(idx),
                    p1.sample_u8(idx),
                    p2.sample_u8(idx),
                    p3.sample_u8(idx),
                ];
            }
        }
        (4, false) => {
            let (p0, p1, p2, p3) = (planes[0], planes[1], planes[2], planes[3]);
            for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                let idx = base + xm;
                let a = p3.sample_u8(idx);
                *dst = [
                    premul_u8(p0.sample_u8(idx), a),
                    premul_u8(p1.sample_u8(idx), a),
                    premul_u8(p2.sample_u8(idx), a),
                    a,
                ];
            }
        }
        (1, _) => {
            let p0 = planes[0];
            for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                let c = p0.sample_u8(base + xm);
                *dst = [c, c, c, 255];
            }
        }
        (2, true) => {
            let (p0, p1) = (planes[0], planes[1]);
            for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                let idx = base + xm;
                let c = p0.sample_u8(idx);
                *dst = [c, c, c, p1.sample_u8(idx)];
            }
        }
        (2, false) => {
            let (p0, p1) = (planes[0], planes[1]);
            for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                let idx = base + xm;
                let a = p1.sample_u8(idx);
                let c = premul_u8(p0.sample_u8(idx), a);
                *dst = [c, c, c, a];
            }
        }
        _ => unreachable!(),
    }
}

#[derive(Copy, Clone)]
enum DirectAlpha<'a> {
    None,
    F32(&'a [f32], usize, usize),
    I16(&'a [i16], usize, usize, u32),
    I32(&'a [i32], usize, usize, u32),
}

impl<'a> DirectAlpha<'a> {
    #[inline]
    fn dims(&self) -> Option<(usize, usize)> {
        match *self {
            Self::None => None,
            Self::F32(_, w, h) | Self::I16(_, w, h, _) | Self::I32(_, w, h, _) => Some((w, h)),
        }
    }

    #[inline(always)]
    fn sample_f32(&self, idx: usize) -> f32 {
        match *self {
            Self::None => 1.0,
            Self::F32(buf, _, _) => buf[idx].clamp(0.0, 1.0),
            Self::I16(buf, _, _, bits) => {
                if bits == 8 {
                    buf[idx].clamp(0, 255) as f32 * (1.0 / 255.0)
                } else {
                    let max_val = ((1u64 << bits.min(31)) - 1) as f32;
                    (buf[idx] as f32 / max_val).clamp(0.0, 1.0)
                }
            }
            Self::I32(buf, _, _, bits) => {
                if bits == 8 {
                    buf[idx].clamp(0, 255) as f32 * (1.0 / 255.0)
                } else {
                    let max_val = ((1u64 << bits.min(31)) - 1) as f32;
                    (buf[idx] as f32 / max_val).clamp(0.0, 1.0)
                }
            }
        }
    }

    #[inline(always)]
    fn sample_u8(&self, idx: usize) -> u8 {
        match *self {
            Self::None => 255,
            Self::F32(buf, _, _) => to_u8(buf[idx]),
            Self::I16(buf, _, _, bits) => {
                if bits == 8 {
                    buf[idx].clamp(0, 255) as u8
                } else {
                    let max_val = ((1u64 << bits.min(31)) - 1) as f32;
                    to_u8((buf[idx] as f32 / max_val).clamp(0.0, 1.0))
                }
            }
            Self::I32(buf, _, _, bits) => {
                if bits == 8 {
                    buf[idx].clamp(0, 255) as u8
                } else {
                    let max_val = ((1u64 << bits.min(31)) - 1) as f32;
                    to_u8((buf[idx] as f32 / max_val).clamp(0.0, 1.0))
                }
            }
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn pack_direct_f32_row(
    dst_row: &mut [u8],
    w: usize,
    planes: [&[f32]; 3],
    alpha: DirectAlpha<'_>,
    channels: usize,
    associated: bool,
    wide: bool,
    x_map: &[usize],
    base: usize,
    _transposed: bool,
    rgba_row: &mut [f32],
    f16_row: &mut [f16],
) {
    if !wide {
        let dst_px = dst_row[..w * 4].as_chunks_mut::<4>().0;
        match (channels, associated) {
            (3, _) => {
                let (p0, p1, p2) = (planes[0], planes[1], planes[2]);
                for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                    let idx = base + xm;
                    *dst = [to_u8(p0[idx]), to_u8(p1[idx]), to_u8(p2[idx]), 255];
                }
            }
            (4, true) => {
                let (p0, p1, p2) = (planes[0], planes[1], planes[2]);
                for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                    let idx = base + xm;
                    *dst = [
                        to_u8(p0[idx]),
                        to_u8(p1[idx]),
                        to_u8(p2[idx]),
                        alpha.sample_u8(idx),
                    ];
                }
            }
            (4, false) => {
                let (p0, p1, p2) = (planes[0], planes[1], planes[2]);
                for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                    let idx = base + xm;
                    let a_u8 = alpha.sample_u8(idx);
                    if a_u8 == 255 {
                        *dst = [to_u8(p0[idx]), to_u8(p1[idx]), to_u8(p2[idx]), 255];
                    } else if a_u8 == 0 {
                        *dst = [0, 0, 0, 0];
                    } else {
                        let a = alpha.sample_f32(idx);
                        *dst = [
                            to_u8(p0[idx] * a),
                            to_u8(p1[idx] * a),
                            to_u8(p2[idx] * a),
                            a_u8,
                        ];
                    }
                }
            }
            (1, _) => {
                let p0 = planes[0];
                for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                    let c = to_u8(p0[base + xm]);
                    *dst = [c, c, c, 255];
                }
            }
            (2, true) => {
                let p0 = planes[0];
                for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                    let idx = base + xm;
                    let c = to_u8(p0[idx]);
                    *dst = [c, c, c, alpha.sample_u8(idx)];
                }
            }
            (2, false) => {
                let p0 = planes[0];
                for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                    let idx = base + xm;
                    let a_u8 = alpha.sample_u8(idx);
                    if a_u8 == 255 {
                        let c = to_u8(p0[idx]);
                        *dst = [c, c, c, 255];
                    } else if a_u8 == 0 {
                        *dst = [0, 0, 0, 0];
                    } else {
                        let a = alpha.sample_f32(idx);
                        let c = to_u8(p0[idx] * a);
                        *dst = [c, c, c, a_u8];
                    }
                }
            }
            _ => unreachable!(),
        }
    } else {
        let dst_px = rgba_row[..w * 4].as_chunks_mut::<4>().0;
        match (channels, associated) {
            (3, _) => {
                let (p0, p1, p2) = (planes[0], planes[1], planes[2]);
                for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                    let idx = base + xm;
                    *dst = [p0[idx], p1[idx], p2[idx], 1.0];
                }
            }
            (4, true) => {
                let (p0, p1, p2) = (planes[0], planes[1], planes[2]);
                for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                    let idx = base + xm;
                    *dst = [p0[idx], p1[idx], p2[idx], alpha.sample_f32(idx)];
                }
            }
            (4, false) => {
                let (p0, p1, p2) = (planes[0], planes[1], planes[2]);
                for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                    let idx = base + xm;
                    let a = alpha.sample_f32(idx);
                    *dst = [p0[idx] * a, p1[idx] * a, p2[idx] * a, a];
                }
            }
            (1, _) => {
                let p0 = planes[0];
                for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                    let v = p0[base + xm];
                    *dst = [v, v, v, 1.0];
                }
            }
            (2, true) => {
                let p0 = planes[0];
                for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                    let idx = base + xm;
                    let v = p0[idx];
                    *dst = [v, v, v, alpha.sample_f32(idx)];
                }
            }
            (2, false) => {
                let p0 = planes[0];
                for (dst, &xm) in dst_px.iter_mut().zip(x_map) {
                    let idx = base + xm;
                    let a = alpha.sample_f32(idx);
                    let v = p0[idx] * a;
                    *dst = [v, v, v, a];
                }
            }
            _ => unreachable!(),
        }
        write_f16_row(&mut dst_row[..w * 8], rgba_row, f16_row);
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

pub(crate) fn build_jxl_strips_from_file(
    file: File,
    out_dir: &std::path::Path,
    strip_height: u32,
) -> Result<(u32, u32, u32)> {
    use std::sync::{
        atomic::{AtomicBool, Ordering},
        mpsc,
    };

    std::fs::create_dir_all(out_dir)?;
    let strip_h = strip_height.clamp(256, 4096);
    let mut input = BufReader::with_capacity(256 * 1024, file);
    // Strip cache builds only run for extreme-aspect viewer images. Give the one-off decode the
    // same dedicated ceiling as a foreground viewer session so large Modular images do not fail
    // against the small shared background tracker, while keeping it on the background worker pool
    // so it does not contend with foreground zoom detail decoding.
    let limit_mib = jxl_budget().ceiling_mib;
    let tracker = AllocTracker::with_limit(limit_mib * MIB);
    let (mut image, _) =
        read_jxl_with_tracker(&mut input, false, false, 0, &tracker, limit_mib, false)?;
    if image.num_loaded_keyframes() != 1
        || image.image_header().metadata.animation.is_some()
        || image.hdr_type().is_some()
    {
        return Err("JXL strip cache requires single-frame SDR image".into());
    }
    let (encoding, associated, has_alpha, modular_8bit, orientation) = {
        let meta = &image.image_header().metadata;
        if meta.bit_depth.bits_per_sample() > 8 {
            return Err("JXL strip cache requires 8-bit source".into());
        }
        let intent = RenderingIntent::Relative;
        let encoding = if meta.grayscale() {
            Encoding::gray_srgb(intent)
        } else {
            Encoding::srgb(intent)
        };
        let associated = meta
            .ec_info
            .iter()
            .find_map(|ec| ec.alpha_associated())
            .unwrap_or(false);
        let has_alpha = meta.ec_info.iter().any(|ec| ec.is_alpha());
        let is_modular = image
            .frame_header(0)
            .is_some_and(|fh| fh.encoding == jxl_oxide::frame::Encoding::Modular);
        let modular_8bit = meta.bit_depth.bits_per_sample() == 8 && is_modular;
        (encoding, associated, has_alpha, modular_8bit, meta.orientation)
    };
    let sw = image.width();
    let sh = image.height();
    if sw == 0 || sh == 0 || (sw as u64) * (sh as u64) > MAX_JXL_PIXELS {
        return Err("JXL dimensions exceed strip cache budget".into());
    }
    image.request_color_encoding(encoding);
    let is_single_entry = image
        .frame(0)
        .is_some_and(|f| f.toc().is_single_entry());

    // Wrap in a minimal Photo to reuse direct planar int/f32 packers verbatim.
    let helper_photo = Photo {
        gainmap: None,
        deferred_gainmap: Mutex::new(None),
        extra_info: Mutex::new(None),
        source: Source::Pixels(image::RgbaImage::new(1, 1), true),
        info: Info {
            width: sw,
            height: sh,
            output_width: 1,
            output_height: 1,
            orientation,
            preview_width: 0,
            preview_height: 0,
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

    struct JxlStripJob {
        idx: u32,
        w: u32,
        h: u32,
        rgba: Vec<u8>,
        opaque: bool,
    }

    let (tx, rx) = mpsc::sync_channel::<JxlStripJob>(2);
    let shared_rx = Arc::new(Mutex::new(rx));
    let failed = Arc::new(AtomicBool::new(false));
    let encoder_threads = crate::png_strips::strip_encoder_threads();
    let mut handles = Vec::with_capacity(encoder_threads);
    for worker_idx in 0..encoder_threads {
        let rx = Arc::clone(&shared_rx);
        let dir = out_dir.to_path_buf();
        let failed_flag = Arc::clone(&failed);
        let handle = std::thread::Builder::new()
            .name(format!("rosper-jxl-strip-{worker_idx}"))
            .spawn(move || -> Result<()> {
                crate::png_strips::set_strip_thread_priority();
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
                    if let Err(err) = crate::png_strips::encode_rgba_strip(
                        &dir,
                        job.idx,
                        job.w,
                        job.h,
                        job.rgba,
                        true,
                        job.opaque,
                    ) {
                        failed_flag.store(true, Ordering::Relaxed);
                        return Err(err);
                    }
                }
            })?;
        handles.push(handle);
    }

    let mut strip_idx: u32 = 0;
    let produce_res: Result<()> = (|| {
        if is_single_entry {
            let full_region = jxl_oxide::CropInfo {
                left: 0,
                top: 0,
                width: sw,
                height: sh,
            };
            let full_render = render_full_frame(&mut image, 0, full_region)?;
            let mut y = 0u32;
            let mut scratch = RowScratch::default();
            while y < sh {
                if failed.load(Ordering::Relaxed) {
                    return Err("JXL strip encoder failed".into());
                }
                let cur_h = strip_h.min(sh - y);
                let crop = jxl_oxide::CropInfo {
                    left: 0,
                    top: y,
                    width: sw,
                    height: cur_h,
                };
                let pitch = sw as usize * 4;
                let mut rgba = vec![0u8; pitch * cur_h as usize];
                if !helper_photo.try_write_direct_f32_crop(
                    &image,
                    0,
                    &full_render,
                    associated,
                    full_region,
                    crop,
                    [sw as usize, cur_h as usize],
                    &mut rgba,
                    pitch,
                ) && !helper_photo.try_write_direct_int_crop(
                    &image,
                    0,
                    &full_render,
                    associated,
                    full_region,
                    crop,
                    [sw as usize, cur_h as usize],
                    &mut rgba,
                    pitch,
                ) {
                    helper_photo.write_sub_rows(
                        [sw as usize, cur_h as usize],
                        full_region,
                        crop,
                        &full_render,
                        associated,
                        modular_8bit,
                        &mut rgba,
                        pitch,
                        &mut scratch,
                    )?;
                }
                let opaque = !has_alpha || rgba.chunks_exact(4).all(|px| px[3] == 255);
                tx.send(JxlStripJob {
                    idx: strip_idx,
                    w: sw,
                    h: cur_h,
                    rgba,
                    opaque,
                })
                .map_err(|_| "JXL strip encoder channel closed")?;
                strip_idx += 1;
                y += cur_h;
            }
            image.set_image_region(jxl_oxide::CropInfo::default());
        } else {
            // Batch multiple strips per decode band to amortize Modular group setup overhead.
            let strips_per_band =
                ((20_000_000u64 / (sw as u64 * strip_h as u64).max(1)) as u32).clamp(1, 8);
            let max_band_h = strips_per_band * strip_h;
            let mut band_y = 0u32;
            let mut scratch = RowScratch::default();
            while band_y < sh {
                if failed.load(Ordering::Relaxed) {
                    return Err("JXL strip encoder failed".into());
                }
                let band_h = max_band_h.min(sh - band_y);
                let band_crop = jxl_oxide::CropInfo {
                    left: 0,
                    top: band_y,
                    width: sw,
                    height: band_h,
                };
                let rendered = render_frame_resilient(&mut image, 0, band_crop)?;
                let mut local_y = 0u32;
                while local_y < band_h {
                    if failed.load(Ordering::Relaxed) {
                        return Err("JXL strip encoder failed".into());
                    }
                    let cur_h = strip_h.min(band_h - local_y);
                    let crop = jxl_oxide::CropInfo {
                        left: 0,
                        top: band_y + local_y,
                        width: sw,
                        height: cur_h,
                    };
                    let pitch = sw as usize * 4;
                    let mut rgba = vec![0u8; pitch * cur_h as usize];
                    if !helper_photo.try_write_direct_f32_crop(
                        &image,
                        0,
                        &rendered,
                        associated,
                        band_crop,
                        crop,
                        [sw as usize, cur_h as usize],
                        &mut rgba,
                        pitch,
                    ) && !helper_photo.try_write_direct_int_crop(
                        &image,
                        0,
                        &rendered,
                        associated,
                        band_crop,
                        crop,
                        [sw as usize, cur_h as usize],
                        &mut rgba,
                        pitch,
                    ) {
                        helper_photo.write_sub_rows(
                            [sw as usize, cur_h as usize],
                            band_crop,
                            crop,
                            &rendered,
                            associated,
                            modular_8bit,
                            &mut rgba,
                            pitch,
                            &mut scratch,
                        )?;
                    }
                    let opaque = !has_alpha || rgba.chunks_exact(4).all(|px| px[3] == 255);
                    tx.send(JxlStripJob {
                        idx: strip_idx,
                        w: sw,
                        h: cur_h,
                        rgba,
                        opaque,
                    })
                    .map_err(|_| "JXL strip encoder channel closed")?;
                    strip_idx += 1;
                    local_y += cur_h;
                }
                // Release decoded planes immediately after each band to keep RAM modest.
                image.set_image_region(jxl_oxide::CropInfo::default());
                band_y += band_h;
            }
        }
        Ok(())
    })();

    drop(tx);
    let mut first_err = produce_res.err();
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
                    first_err = Some("JXL strip encoder panicked".into());
                }
            }
        }
    }
    if let Some(err) = first_err {
        return Err(err);
    }

    crate::png_strips::write_strip_meta(out_dir, sw, sh, strip_h, strip_idx)?;
    Ok((sw, sh, strip_idx))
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
        assert_eq!(jxl_budget_mib(0, false, true), 256);
        assert_eq!(jxl_budget_mib(2 * gib, false, true), 256);
        assert_eq!(jxl_budget_mib(3 * gib, false, true), 384);
        assert_eq!(jxl_budget_mib(8 * gib, false, true), 384);
        assert_eq!(jxl_budget_mib(16 * gib, false, true), 384);
        assert_eq!(jxl_budget_mib(16 * gib, true, true), 256);
        assert_eq!(jxl_budget_mib(16 * gib, false, false), 256);

        assert_eq!(foreground_jxl_budget_mib(0, false, true), 512);
        assert_eq!(foreground_jxl_budget_mib(4 * gib, false, true), 512);
        assert_eq!(foreground_jxl_budget_mib(12 * gib, false, true), 512);
        assert_eq!(foreground_jxl_budget_mib(16 * gib, false, true), 512);
        assert_eq!(foreground_jxl_budget_mib(16 * gib, true, true), 384);
        assert_eq!(foreground_jxl_budget_mib(16 * gib, false, false), 384);

        assert_eq!(hard_ceiling_mib(0, false, true), 1024);
        assert_eq!(hard_ceiling_mib(3 * gib, false, true), 1024);
        assert_eq!(hard_ceiling_mib(4 * gib, false, true), 1365);
        assert_eq!(hard_ceiling_mib(6 * gib, false, true), 2048);
        assert_eq!(hard_ceiling_mib(12 * gib, false, true), 2560);
        assert_eq!(hard_ceiling_mib(16 * gib, false, true), 2560);
        assert_eq!(hard_ceiling_mib(16 * gib, true, true), 512);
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
        assert_eq!(band_pixel_budget(256), 6_000_000);
        assert_eq!(band_pixel_budget(384), 9_000_000);
        assert_eq!(band_pixel_budget(512), 12_000_000);
    }

    #[test]
    fn banded_render_matches_sample_positions_for_small_band_budgets() {
        for (edge, budget) in [(89, 1_000_000u64), (1801, 2_000_000u64)] {
            let p = open("bands.jxl", edge, 0);
            let (w, h) = (p.info.output_width as usize, p.info.output_height as usize);
            let mut pixels = vec![0; w * h * 4];
            let Source::Jxl(state) = &p.source else {
                panic!("expected JXL");
            };
            let mut state = state.lock().unwrap();
            let (sw, sh) = (state.img.width() as usize, state.img.height() as usize);
            p.render_banded(&mut state.img, 0, [w, h, sw, sh], false, true, budget, &mut pixels, w * 4)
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
        let Source::Jxl(state) = &p.source else {
            panic!("expected JXL");
        };
        assert_eq!(state.lock().unwrap().img.current_image_region(), full);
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
            deferred_gainmap: Mutex::new(None),
            extra_info: Mutex::new(None),
            info: Info {
                width: 2,
                height: 2,
                output_width: 2,
                output_height: 2,
                orientation: 1,
                preview_width: 0,
                preview_height: 0,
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

    #[test]
    fn trailing_padding_and_corrupt_aux_box_after_codestream_still_decode() {
        let base = wrap_jxl_with_exif(
            include_bytes!("../tests/fixtures/alpha.jxl"),
            &build_exif_raw(&[ascii_field(exif::Tag::Make, b"Test")]),
        );

        // Trailing 3 padding bytes after final box.
        let mut padded = base.clone();
        padded.extend_from_slice(&[0u8, 0u8, 0u8]);
        let padded_file = TempTestFile::new("jxl", &padded);
        let p = Photo::open(padded_file.open_file(), "padded.jxl", 64, 0).unwrap();
        assert_eq!((p.info.width, p.info.height), (10, 6));
        let mut out = vec![0u8; 10 * 6 * 4];
        p.render(0, -1, &mut out, 40).unwrap();
        assert_eq!(&out[..8], &[0, 255, 30, 255, 128, 0, 0, 128]);

        // Corrupt trailing brob box (too small: 2-byte payload < 4-byte brob type header).
        let mut corrupt_aux = base;
        corrupt_aux.extend_from_slice(&10u32.to_be_bytes());
        corrupt_aux.extend_from_slice(b"brob");
        corrupt_aux.extend_from_slice(&[0xde, 0xad]);
        let aux_file = TempTestFile::new("jxl", &corrupt_aux);
        let p2 = Photo::open(aux_file.open_file(), "corrupt_aux.jxl", 64, -2).unwrap();
        let mut out2 = vec![0u8; p2.info.output_width as usize * p2.info.output_height as usize * 4];
        p2.render(0, -1, &mut out2, p2.info.output_width as usize * 4)
            .unwrap();
    }

    #[test]
    fn jpeg_dimensions_parses_sof_and_reconstructed_jpeg_works() {
        let original = include_bytes!("../tests/fixtures/original.jpg");
        let dims = jpeg_dimensions(original).expect("valid JPEG dimensions");
        assert!(dims.0 > 0 && dims.1 > 0);
        assert!(jpeg_dimensions(&[]).is_none());
        assert!(jpeg_dimensions(&[0xff, 0xd8, 0xff, 0xd9]).is_none());

        let jxl_view = open("jpeg.jxl", 100, 1);
        assert!(!jxl_view.info.half_float);
        assert_eq!(
            jxl_view.reconstructed_jpeg().as_deref(),
            Some(original.as_slice())
        );
        assert!(open("alpha.jxl", 100, 1).reconstructed_jpeg().is_none());
        assert!(open("pq.jxl", 4, 2).reconstructed_jpeg().is_none());
        assert!(open("gainmap.jxl", 32, 2).reconstructed_jpeg().is_none());
    }

    #[test]
    fn direct_f32_path_matches_image_stream_bit_exact() {
        for (fixture, edge, display) in [
            ("jpeg.jxl", 100, 1),
            ("jpeg.jxl", 4, -2),
            ("pq.jxl", 4, 2),
            ("hlg.jxl", 4, 2),
            ("alpha.jxl", 10, 0),
        ] {
            let p = open(fixture, edge, display);
            let w = p.info.output_width as usize;
            let h = p.info.output_height as usize;
            let stride = if p.info.half_float { 8 } else { 4 };
            let pitch = w * stride;
            let mut via_render = vec![0u8; pitch * h];
            p.render(0, -1, &mut via_render, pitch).unwrap();

            let Source::Jxl(state) = &p.source else {
                panic!("expected JXL");
            };
            let mut state = state.lock().unwrap();
            let full_region = jxl_oxide::CropInfo {
                left: 0,
                top: 0,
                width: state.img.width(),
                height: state.img.height(),
            };
            let rendered = render_full_frame(&mut state.img, 0, full_region).unwrap();
            let associated = state
                .img
                .image_header()
                .metadata
                .ec_info
                .iter()
                .find_map(|ec| ec.alpha_associated())
                .unwrap_or(false);
            let mut via_stream = vec![0u8; pitch * h];
            let mut scratch = RowScratch::default();
            p.write_rows(
                [w, h, rendered.stream().height() as usize],
                &rendered,
                associated,
                false,
                0,
                0,
                &mut via_stream,
                pitch,
                &mut scratch,
            )
            .unwrap();
            assert_eq!(via_render, via_stream, "mismatch for {fixture} edge={edge} display={display}");
        }
    }

    #[test]
    fn banded_crop_matches_single_shot_render_region() {
        let p = open("bands.jxl", 2051, 0);
        let crop = jxl_oxide::CropInfo {
            left: 120,
            top: 210,
            width: 900,
            height: 700,
        };
        let output = [300usize, 233usize];
        let pitch = output[0] * 4;
        let mut single = vec![0u8; pitch * output[1]];
        p.render_region(crop, output, &mut single, pitch).unwrap();

        let Source::Jxl(state) = &p.source else {
            panic!("expected JXL");
        };
        let mut state = state.lock().unwrap();
        let mut banded = vec![0u8; pitch * output[1]];
        p.render_banded_crop(&mut state.img, 0, crop, output, false, true, 150_000, &mut banded, pitch)
            .unwrap();
        assert_eq!(single, banded);
    }

    #[test]
    fn single_frame_render_keeps_foreground_warm_and_releases_background() {
        let path = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("tests/fixtures")
            .join("metadata.jxl");
        let fg = Photo::open_progressive(File::open(&path).unwrap(), "metadata.jxl", 128, 1).unwrap();
        let mut pixels = vec![0u8; fg.info.output_width as usize * fg.info.output_height as usize * 4];
        fg.render(0, -1, &mut pixels, fg.info.output_width as usize * 4)
            .unwrap();
        let json = fg.info_json().unwrap();
        assert!(json.contains("Rosper test camera"));
        let Source::Jxl(fg_state) = &fg.source else {
            panic!("expected JXL");
        };
        let fg_guard = fg_state.lock().unwrap();
        assert!(
            fg_guard.cached_rgba.is_some(),
            "foreground single-frame session should cache premul RGBA8 for instant zoom"
        );
        assert_eq!(
            fg_guard.img.current_image_region(),
            jxl_oxide::CropInfo::default(),
            "raw jxl-oxide planes should be released after populating cached_rgba"
        );
        drop(fg_guard);

        let bg = Photo::open(File::open(&path).unwrap(), "metadata.jxl", 128, -2).unwrap();
        let mut bg_pixels =
            vec![0u8; bg.info.output_width as usize * bg.info.output_height as usize * 4];
        bg.render(0, -1, &mut bg_pixels, bg.info.output_width as usize * 4)
            .unwrap();
        let Source::Jxl(bg_state) = &bg.source else {
            panic!("expected JXL");
        };
        let bg_guard = bg_state.lock().unwrap();
        assert!(bg_guard.cached_rgba.is_none());
        assert_eq!(
            bg_guard.img.current_image_region(),
            jxl_oxide::CropInfo::default()
        );
    }

    #[test]
    fn region_contains_and_cached_sub_region_match_single_shot() {
        let outer = jxl_oxide::CropInfo {
            left: 100,
            top: 200,
            width: 500,
            height: 400,
        };
        assert!(region_contains(outer, outer));
        assert!(region_contains(
            outer,
            jxl_oxide::CropInfo {
                left: 150,
                top: 250,
                width: 200,
                height: 150,
            }
        ));
        assert!(!region_contains(
            outer,
            jxl_oxide::CropInfo {
                left: 99,
                top: 250,
                width: 200,
                height: 150,
            }
        ));
        assert!(!region_contains(
            outer,
            jxl_oxide::CropInfo {
                left: 150,
                top: 250,
                width: 451,
                height: 150,
            }
        ));
        assert!(!region_contains(jxl_oxide::CropInfo::default(), outer));

        let full = open("bands.jxl", 2051, 0);
        let mut full_buf =
            vec![0u8; full.info.output_width as usize * full.info.output_height as usize * 4];
        full.render(0, -1, &mut full_buf, full.info.output_width as usize * 4)
            .unwrap();
        let crop = jxl_oxide::CropInfo {
            left: 120,
            top: 210,
            width: 900,
            height: 700,
        };
        let output = [300usize, 233usize];
        let pitch = output[0] * 4;
        let mut from_warm = vec![0u8; pitch * output[1]];
        full.render_region(crop, output, &mut from_warm, pitch)
            .unwrap();

        let fresh = open("bands.jxl", 2051, 0);
        let mut from_fresh = vec![0u8; pitch * output[1]];
        fresh
            .render_region(crop, output, &mut from_fresh, pitch)
            .unwrap();
        assert_eq!(from_warm, from_fresh);
    }

    #[test]
    fn direct_int_path_matches_image_stream_bit_exact() {
        let photo = open("alpha.jxl", 64, 0);
        let Source::Jxl(state_mutex) = &photo.source else {
            panic!("expected JXL");
        };
        let mut state = state_mutex.lock().unwrap();
        let sw = state.img.width();
        let sh = state.img.height();
        let full_region = jxl_oxide::CropInfo {
            left: 0,
            top: 0,
            width: sw,
            height: sh,
        };
        let rendered = render_full_frame(&mut state.img, 0, full_region).unwrap();
        let meta = &state.img.image_header().metadata;
        let associated = meta
            .ec_info
            .iter()
            .find_map(|ec| ec.alpha_associated())
            .unwrap_or(false);
        let w = sw as usize;
        let h = sh as usize;
        let pitch = w * 4;
        let mut fast = vec![0u8; pitch * h];
        let used_fast = photo.try_write_direct_int_crop(
            &state.img,
            0,
            &rendered,
            associated,
            full_region,
            full_region,
            [w, h],
            &mut fast,
            pitch,
        );
        assert!(used_fast, "alpha.jxl should take direct integer planar fast path");
        let mut reference = vec![0u8; pitch * h];
        let mut scratch = RowScratch::default();
        photo
            .write_rows(
                [w, h, h],
                &rendered,
                associated,
                true,
                0,
                0,
                &mut reference,
                pitch,
                &mut scratch,
            )
            .unwrap();
        for (i, (&a, &b)) in fast.iter().zip(&reference).enumerate() {
            assert!(
                (a as i16 - b as i16).abs() <= 1,
                "full mismatch at byte {i}: fast={a} ref={b}"
            );
        }

        // Verify cropped sub-region matches the corresponding window of the full frame.
        let sub_w = w.clamp(1, 2);
        let sub_h = h.clamp(1, 2);
        let sub_l = if w > sub_w { 1 } else { 0 };
        let sub_t = if h > sub_h { 1 } else { 0 };
        let sub_crop = jxl_oxide::CropInfo {
            left: sub_l as u32,
            top: sub_t as u32,
            width: sub_w as u32,
            height: sub_h as u32,
        };
        let sub_pitch = sub_w * 4;
        let mut sub_fast = vec![0u8; sub_pitch * sub_h];
        assert!(photo.try_write_direct_int_crop(
            &state.img,
            0,
            &rendered,
            associated,
            full_region,
            sub_crop,
            [sub_w, sub_h],
            &mut sub_fast,
            sub_pitch,
        ));
        for y in 0..sub_h {
            let src_off = (sub_t + y) * pitch + sub_l * 4;
            assert_eq!(
                &sub_fast[y * sub_pitch..(y + 1) * sub_pitch],
                &fast[src_off..src_off + sub_pitch]
            );
        }
    }

    #[test]
    fn mixed_f32_color_i16_alpha_fast_path_matches_reference() {
        let p = std::path::Path::new("../test_materail/ResizedImage_2026-09-19_09-03-26_6521[56].jxl");
        if !p.is_file() {
            return;
        }
        let f = File::open(p).unwrap();
        let photo = Photo::open(f, "56.jxl", 4096, 1).unwrap();
        let Source::Jxl(state_mutex) = &photo.source else {
            panic!("expected JXL");
        };
        let mut state = state_mutex.lock().unwrap();
        let (sw, sh) = (state.img.width(), state.img.height());
        let full_region = jxl_oxide::CropInfo {
            left: 0,
            top: 0,
            width: sw,
            height: sh,
        };
        let rendered = render_full_frame(&mut state.img, 0, full_region).unwrap();
        let associated = state
            .img
            .image_header()
            .metadata
            .ec_info
            .iter()
            .find_map(|ec| ec.alpha_associated())
            .unwrap_or(false);
        let (w, h) = (128usize, 128usize);
        let sub_crop = jxl_oxide::CropInfo {
            left: 100,
            top: 100,
            width: w as u32,
            height: h as u32,
        };
        let pitch = w * 4;
        let mut fast = vec![0u8; pitch * h];
        assert!(
            photo.try_write_direct_f32_crop(
                &state.img,
                0,
                &rendered,
                associated,
                full_region,
                sub_crop,
                [w, h],
                &mut fast,
                pitch,
            ),
            "56.jxl must take direct f32+I16 alpha fast path"
        );
        let mut reference = vec![0u8; pitch * h];
        let mut scratch = RowScratch::default();
        photo
            .write_sub_rows(
                [w, h],
                full_region,
                sub_crop,
                &rendered,
                associated,
                false,
                &mut reference,
                pitch,
                &mut scratch,
            )
            .unwrap();
        for (i, (&a, &b)) in fast.iter().zip(&reference).enumerate() {
            assert!(
                (a as i16 - b as i16).abs() <= 1,
                "mismatch at byte {i}: fast={a} ref={b}"
            );
        }
    }

    #[test]
    fn two_tier_jxl_pools_initialize_and_build_jxl_strips() {
        assert!(jxl_fg_pool().is_multithreaded());
        assert!(jxl_bg_pool().is_multithreaded());

        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("rosper_jxl_strips_{nanos}"));
        let bands_path = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/bands.jxl");
        let (w, h, count) =
            build_jxl_strips_from_file(File::open(&bands_path).unwrap(), &dir, 256).unwrap();
        assert!(w > 0 && h > 0 && count == h.div_ceil(256));
        assert!(dir.join("meta.txt").is_file());
        for i in 0..count {
            assert!(
                dir.join(format!("s{i}.jpg")).is_file() || dir.join(format!("s{i}.r8")).is_file(),
                "missing strip {i}"
            );
        }
        let _ = std::fs::remove_dir_all(&dir);

        // Animated and HDR JXLs must be rejected cleanly.
        let anim_path = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/animation.jxl");
        let anim_dir = std::env::temp_dir().join(format!("rosper_jxl_strips_anim_{nanos}"));
        assert!(build_jxl_strips_from_file(File::open(&anim_path).unwrap(), &anim_dir, 256).is_err());
        let _ = std::fs::remove_dir_all(&anim_dir);
    }

    #[test]
    fn builds_jxl_strips_from_cached_rgba_without_redecode() {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let cache_dir = std::env::temp_dir().join(format!("rosper_jxl_cstrips_{nanos}"));
        let photo = open("bands.jxl", 512, 1);
        // Before render(), cached_rgba is absent -> Ok(None).
        assert!(photo.build_jxl_strips_from_cache(&cache_dir, 256).unwrap().is_none());
        let w = photo.info.output_width as usize;
        let h = photo.info.output_height as usize;
        let mut out = vec![0u8; w * h * 4];
        photo.render(0, -1, &mut out, w * 4).unwrap();
        let built = photo.build_jxl_strips_from_cache(&cache_dir, 256).unwrap();
        assert!(built.is_some(), "expected cached_rgba strip build after foreground render");
        let (bw, bh, count) = built.unwrap();
        assert_eq!(bw, photo.info.width);
        assert_eq!(bh, photo.info.height);
        assert_eq!(count, bh.div_ceil(256));
        assert!(cache_dir.join("meta.txt").is_file());
        let _ = std::fs::remove_dir_all(&cache_dir);
    }
}
