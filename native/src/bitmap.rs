//! NDK bitmap access. The destination is a new mutable software Bitmap that has
//! not yet been handed to the UI or uploaded to the GPU.
use crate::decoder::{Photo, Result};
use jni::{JNIEnv, objects::JObject, sys::jobject};
use std::ffi::c_void;

#[derive(Default)]
#[repr(C)]
struct BitmapInfo {
    width: u32,
    height: u32,
    stride: u32,
    format: i32,
    flags: u32,
}

#[link(name = "jnigraphics")]
unsafe extern "C" {
    fn AndroidBitmap_getInfo(
        env: *mut jni::sys::JNIEnv,
        bitmap: jobject,
        info: *mut BitmapInfo,
    ) -> i32;
    fn AndroidBitmap_lockPixels(
        env: *mut jni::sys::JNIEnv,
        bitmap: jobject,
        addr: *mut *mut c_void,
    ) -> i32;
    fn AndroidBitmap_unlockPixels(env: *mut jni::sys::JNIEnv, bitmap: jobject) -> i32;
}

struct Lock<'a, 'j>(&'a JNIEnv<'j>, &'a JObject<'j>);
impl Drop for Lock<'_, '_> {
    fn drop(&mut self) {
        unsafe {
            AndroidBitmap_unlockPixels(self.0.get_raw(), self.1.as_raw());
        }
    }
}

pub fn draw<'j>(
    env: &JNIEnv<'j>,
    bitmap: &JObject<'j>,
    photo: &Photo,
    index: usize,
    channel: i32,
) -> Result<i64> {
    with_pixels(
        env,
        bitmap,
        photo.info.output_width,
        photo.info.output_height,
        photo.info.half_float,
        |pixels, pitch| photo.render(index, channel, pixels, pitch),
    )
}

pub fn with_pixels<'j, T>(
    env: &JNIEnv<'j>,
    bitmap: &JObject<'j>,
    width: u32,
    height: u32,
    wide: bool,
    write: impl FnOnce(&mut [u8], usize) -> Result<T>,
) -> Result<T> {
    let mut info = BitmapInfo::default();
    let rgb8 = !wide;
    // Match the AndroidBitmapInfo C ABI and validate the complete pixel layout
    // before constructing a slice over the memory supplied by the platform.
    if unsafe { AndroidBitmap_getInfo(env.get_raw(), bitmap.as_raw(), &mut info) } != 0
        || info.width != width
        || info.height != height
        || info.format != if rgb8 { 1 } else { 9 }
        || info.stride < info.width * if rgb8 { 4 } else { 8 }
    {
        return Err("Unexpected Android bitmap layout".into());
    }
    let mut pixels = std::ptr::null_mut();
    if unsafe { AndroidBitmap_lockPixels(env.get_raw(), bitmap.as_raw(), &mut pixels) } != 0 {
        return Err("Cannot access bitmap pixels".into());
    }
    let _lock = Lock(env, bitmap);
    let len = (info.stride as usize)
        .checked_mul(info.height as usize)
        .filter(|n| *n <= isize::MAX as usize)
        .ok_or("Bitmap is too large")?;
    if pixels.is_null() {
        return Err("Missing bitmap pixels".into());
    }
    write(
        unsafe { std::slice::from_raw_parts_mut(pixels.cast(), len) },
        info.stride as usize,
    )
}
