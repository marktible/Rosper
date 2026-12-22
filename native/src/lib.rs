#[cfg(target_os = "android")]
mod bitmap;
pub mod decoder;
mod gainmap;
pub mod png_strips;

use decoder::{Photo, Result};
use jni::{
    JNIEnv,
    objects::{JClass, JString},
    sys::{jboolean, jint, jlong, jstring},
};
use std::{
    borrow::Cow,
    collections::HashMap,
    fs::File,
    os::fd::FromRawFd,
    panic::{AssertUnwindSafe, catch_unwind},
    sync::{
        Arc, LazyLock, Mutex,
        atomic::{AtomicI64, Ordering},
    },
};

static PHOTOS: LazyLock<Mutex<HashMap<i64, Arc<Photo>>>> = LazyLock::new(Default::default);
static NEXT: AtomicI64 = AtomicI64::new(1);

fn photo(id: i64) -> Result<Arc<Photo>> {
    PHOTOS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .get(&id)
        .cloned()
        .ok_or_else(|| "Image session is closed".into())
}

// Convert both decode errors and unwinds into recoverable UI errors at the JNI boundary.
fn call<'j, T: Default>(mut env: JNIEnv<'j>, f: impl FnOnce(&mut JNIEnv<'j>) -> Result<T>) -> T {
    let result = catch_unwind(AssertUnwindSafe(|| f(&mut env)));
    let error = match result {
        Ok(Ok(v)) => return v,
        Ok(Err(e)) => e.to_string(),
        Err(_) => "Image decoder failed".into(),
    };
    let _ = env.throw_new("java/io/IOException", error);
    T::default()
}

#[cfg(target_os = "android")]
unsafe extern "C" {
    fn mallopt(param: i32, value: i32) -> i32;
}

fn purge_native_allocator() {
    #[cfg(target_os = "android")]
    unsafe {
        if mallopt(-104, 0) == 0 {
            let _ = mallopt(-101, 0);
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_purgeMemory(_: JNIEnv, _: JClass) {
    purge_native_allocator();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_setJxlBudget(
    _: JNIEnv,
    _: JClass,
    total_memory: jlong,
    low_ram: jboolean,
) {
    decoder::configure_jxl_budget(total_memory.max(0) as u64, low_ram != 0);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_open(
    env: JNIEnv,
    _: JClass,
    fd: jint,
    name: JString,
    edge: jint,
    display: jint,
) -> jlong {
    call(env, |env| {
        // The caller transfers ownership with ParcelFileDescriptor.detachFd().
        let file = unsafe { File::from_raw_fd(fd) };
        let name_str = env.get_string(&name)?;
        let name: Cow<str> = (&name_str).into();
        let p = Photo::open(file, &name, edge.max(1) as u32, display)?;
        let id = NEXT.fetch_add(1, Ordering::Relaxed);
        PHOTOS.lock().unwrap_or_else(|e| e.into_inner()).insert(id, Arc::new(p));
        Ok(id)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_openProgressive(
    env: JNIEnv,
    _: JClass,
    fd: jint,
    name: JString,
    edge: jint,
    display: jint,
) -> jlong {
    call(env, |env| {
        let file = unsafe { File::from_raw_fd(fd) };
        let name_str = env.get_string(&name)?;
        let name: Cow<str> = (&name_str).into();
        let p = Photo::open_progressive(file, &name, edge.max(1) as u32, display)?;
        let id = NEXT.fetch_add(1, Ordering::Relaxed);
        PHOTOS.lock().unwrap_or_else(|e| e.into_inner()).insert(id, Arc::new(p));
        Ok(id)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_finishLoading(
    env: JNIEnv,
    _: JClass,
    id: jlong,
) -> jboolean {
    call(env, |_| Ok(u8::from(photo(id)?.finish_loading()?)))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_info(
    env: JNIEnv,
    _: JClass,
    id: jlong,
) -> jstring {
    call(env, |env| {
        Ok(env.new_string(photo(id)?.info_json()?)?.into_raw())
    })
}

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_fastPreview<'j>(
    env: JNIEnv<'j>,
    _: JClass,
    id: jlong,
    bitmap: jni::objects::JObject<'j>,
) -> jboolean {
    call(env, |env| {
        let p = photo(id)?;
        let pw = p.info.preview_width;
        let ph = p.info.preview_height;
        if pw == 0 || ph == 0 {
            return Ok(0);
        }
        let rendered =
            bitmap::with_pixels(env, &bitmap, pw, ph, p.info.half_float, |out, pitch| {
                p.render_fast_preview(out, pitch)
            })?;
        Ok(u8::from(rendered))
    })
}

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_frame<'j>(
    env: JNIEnv<'j>,
    _: JClass,
    id: jlong,
    index: jint,
    channel: jint,
    bitmap: jni::objects::JObject<'j>,
) -> jlong {
    call(env, |env| {
        let p = photo(id)?;
        let index = usize::try_from(index).map_err(|_| "Invalid frame index")?;
        bitmap::draw(env, &bitmap, &p, index, channel)
    })
}

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_region<'j>(
    env: JNIEnv<'j>,
    _: JClass,
    id: jlong,
    left: jint,
    top: jint,
    width: jint,
    height: jint,
    w: jint,
    h: jint,
    bitmap: jni::objects::JObject<'j>,
) {
    call(env, |env| {
        let p = photo(id)?;
        let param = |v: jint| u32::try_from(v).map_err(|_| "Invalid region parameter");
        let crop = jxl_oxide::CropInfo {
            left: param(left)?,
            top: param(top)?,
            width: param(width)?,
            height: param(height)?,
        };
        let (w, h) = (param(w)?, param(h)?);
        bitmap::with_pixels(env, &bitmap, w, h, p.info.half_float, |out, pitch| {
            p.render_region(crop, [w as usize, h as usize], out, pitch)
        })
    })
}

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_gainmap<'j>(
    env: JNIEnv<'j>,
    _: JClass,
    id: jlong,
    bitmap: jni::objects::JObject<'j>,
) {
    call(env, |env| {
        let p = photo(id)?;
        if let Some(map) = p.gainmap.as_deref() {
            bitmap::draw(env, &bitmap, map, 0, -1)?;
            return Ok(());
        }
        let map = p.gainmap_photo().ok_or("Gain map unavailable")?;
        bitmap::draw(env, &bitmap, &map, 0, -1)?;
        Ok(())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_thumbnailJpeg(
    env: JNIEnv,
    _: JClass,
    id: jlong,
) -> jni::sys::jbyteArray {
    call(env, |env| match photo(id)?.thumbnail_jpeg() {
        Some(bytes) => Ok(env.byte_array_from_slice(&bytes)?.into_raw()),
        None => Ok(std::ptr::null_mut()),
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_reconstructJpeg(
    env: JNIEnv,
    _: JClass,
    id: jlong,
) -> jni::sys::jbyteArray {
    call(env, |env| match photo(id)?.reconstructed_jpeg() {
        Some(bytes) => Ok(env.byte_array_from_slice(&bytes)?.into_raw()),
        None => Ok(std::ptr::null_mut()),
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_exifBytes(
    env: JNIEnv,
    _: JClass,
    id: jlong,
) -> jni::sys::jbyteArray {
    call(env, |env| match photo(id)?.exif_bytes() {
        Some(bytes) => Ok(env.byte_array_from_slice(&bytes)?.into_raw()),
        None => Ok(std::ptr::null_mut()),
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_exportJpeg(
    env: JNIEnv,
    _: JClass,
    id: jlong,
    fd: jint,
) {
    call(env, |_| {
        let file = unsafe { File::from_raw_fd(fd) };
        photo(id)?.export(file)
    })
}
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_buildPngStrips<'j>(
    env: JNIEnv<'j>,
    _: JClass,
    fd: jint,
    out_dir: JString<'j>,
    strip_height: jint,
) -> jni::sys::jintArray {
    call(env, |env| {
        let file = unsafe { File::from_raw_fd(fd) };
        let dir_str = env.get_string(&out_dir)?;
        let dir: Cow<str> = (&dir_str).into();
        let (w, h, count) = png_strips::build_png_strips(
            file,
            std::path::Path::new(dir.as_ref()),
            strip_height.max(256) as u32,
        )?;
        purge_native_allocator();
        let arr = env.new_int_array(3)?;
        env.set_int_array_region(&arr, 0, &[w as i32, h as i32, count as i32])?;
        Ok(arr.into_raw())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_buildJxlStrips<'j>(
    env: JNIEnv<'j>,
    _: JClass,
    fd: jint,
    out_dir: JString<'j>,
    strip_height: jint,
) -> jni::sys::jintArray {
    call(env, |env| {
        let file = unsafe { File::from_raw_fd(fd) };
        let dir_str = env.get_string(&out_dir)?;
        let dir: Cow<str> = (&dir_str).into();
        let (w, h, count) = decoder::build_jxl_strips_from_file(
            file,
            std::path::Path::new(dir.as_ref()),
            strip_height.max(256) as u32,
        )?;
        purge_native_allocator();
        let arr = env.new_int_array(3)?;
        env.set_int_array_region(&arr, 0, &[w as i32, h as i32, count as i32])?;
        Ok(arr.into_raw())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_buildJxlStripsFromSession<'j>(
    env: JNIEnv<'j>,
    _: JClass,
    id: jlong,
    out_dir: JString<'j>,
    strip_height: jint,
) -> jni::sys::jintArray {
    call(env, |env| {
        let dir_str = env.get_string(&out_dir)?;
        let dir: Cow<str> = (&dir_str).into();
        let res = photo(id)?.build_jxl_strips_from_cache(
            std::path::Path::new(dir.as_ref()),
            strip_height.max(256) as u32,
        )?;
        purge_native_allocator();
        match res {
            Some((w, h, count)) => {
                let arr = env.new_int_array(3)?;
                env.set_int_array_region(&arr, 0, &[w as i32, h as i32, count as i32])?;
                Ok(arr.into_raw())
            }
            None => Ok(std::ptr::null_mut()),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_rosper_gallery_Native_close(_: JNIEnv, _: JClass, id: jlong) {
    let (removed, empty) = {
        let mut guard = PHOTOS.lock().unwrap_or_else(|e| e.into_inner());
        let removed = guard.remove(&id);
        let empty = guard.is_empty();
        (removed, empty)
    };
    drop(removed);
    if empty {
        purge_native_allocator();
    }
}
