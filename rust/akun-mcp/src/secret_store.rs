//! Protects the pairing secret at rest: DPAPI (current user) on Windows, owner-only file mode
//! elsewhere.

use std::fs;
use std::path::Path;

/// Writes a config file that only the current user can read.
pub fn write_private(path: &Path, data: &str) -> std::io::Result<()> {
    #[cfg(unix)]
    {
        use std::io::Write;
        use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
        let mut f = fs::OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .mode(0o600)
            .open(path)?;
        // `mode` only applies to new files, so tighten one written by an older version too.
        f.set_permissions(fs::Permissions::from_mode(0o600))?;
        f.write_all(data.as_bytes())
    }
    #[cfg(not(unix))]
    {
        fs::write(path, data)
    }
}

#[cfg(windows)]
mod dpapi {
    use std::ffi::c_void;
    use std::ptr::{null, null_mut};

    #[repr(C)]
    struct Blob {
        len: u32,
        data: *mut u8,
    }

    type CryptFn = unsafe extern "system" fn(
        *const Blob,
        *const c_void,
        *const Blob,
        *const c_void,
        *const c_void,
        u32,
        *mut Blob,
    ) -> i32;

    #[link(name = "crypt32")]
    extern "system" {
        fn CryptProtectData(
            input: *const Blob,
            description: *const c_void,
            entropy: *const Blob,
            reserved: *const c_void,
            prompt: *const c_void,
            flags: u32,
            output: *mut Blob,
        ) -> i32;
        fn CryptUnprotectData(
            input: *const Blob,
            description: *const c_void,
            entropy: *const Blob,
            reserved: *const c_void,
            prompt: *const c_void,
            flags: u32,
            output: *mut Blob,
        ) -> i32;
    }

    #[link(name = "kernel32")]
    extern "system" {
        fn LocalFree(mem: *mut c_void) -> *mut c_void;
    }

    const UI_FORBIDDEN: u32 = 0x1;

    fn call(f: CryptFn, input: &[u8]) -> Option<Vec<u8>> {
        let input = Blob {
            len: u32::try_from(input.len()).ok()?,
            data: input.as_ptr() as *mut u8,
        };
        let mut output = Blob {
            len: 0,
            data: null_mut(),
        };
        // SAFETY: `input` outlives the call and is not modified. On success Windows returns a
        // buffer of `output.len` bytes that must be released with LocalFree.
        unsafe {
            if f(&input, null(), null(), null(), null(), UI_FORBIDDEN, &mut output) == 0
                || output.data.is_null()
            {
                return None;
            }
            let bytes = std::slice::from_raw_parts(output.data, output.len as usize).to_vec();
            LocalFree(output.data.cast());
            Some(bytes)
        }
    }

    pub fn protect(plain: &[u8]) -> Option<Vec<u8>> {
        call(CryptProtectData, plain)
    }

    pub fn unprotect(sealed: &[u8]) -> Option<Vec<u8>> {
        call(CryptUnprotectData, sealed)
    }
}

/// Encrypts for the current OS user, or returns `None` where no such facility is used.
pub fn protect(plain: &[u8]) -> Option<Vec<u8>> {
    #[cfg(windows)]
    return dpapi::protect(plain);
    #[cfg(not(windows))]
    {
        let _ = plain;
        None
    }
}

pub fn unprotect(sealed: &[u8]) -> Option<Vec<u8>> {
    #[cfg(windows)]
    return dpapi::unprotect(sealed);
    #[cfg(not(windows))]
    {
        let _ = sealed;
        None
    }
}
