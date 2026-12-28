//! tinyasr's C interface (`tinyasr.h`) as the shared library the app loads
//! (`SpeechLibrary.kt`), plus a session that has a clock: with one, tinyasr
//! spaces its re-decodes by how long they really take on this phone.

use std::ffi::{c_char, c_int, c_void};
use std::sync::OnceLock;
use std::time::Instant;

pub use tinyasr::*;

unsafe extern "C" {
    fn tinyasr_session_new(
        models: *const c_void,
        lang: *const c_char,
        clock: Option<extern "C" fn() -> f64>,
        beam: u32,
        low_cpu: c_int,
        err: *mut c_char,
        err_len: usize,
    ) -> *mut c_void;
}

extern "C" fn clock() -> f64 {
    static START: OnceLock<Instant> = OnceLock::new();
    START.get_or_init(Instant::now).elapsed().as_secs_f64()
}

/// `tinyasr_session_new` with the default beam and a monotonic clock.
///
/// # Safety
/// As `tinyasr_session_new`: `models` comes from `tinyasr_load_file` and outlives
/// the session, `lang` is a C string, `err` has room for `err_len` bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn vynkor_session_new(
    models: *const c_void,
    lang: *const c_char,
    low_cpu: c_int,
    err: *mut c_char,
    err_len: usize,
) -> *mut c_void {
    unsafe { tinyasr_session_new(models, lang, Some(clock), 0, low_cpu, err, err_len) }
}
