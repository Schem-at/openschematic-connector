//! Portable hard memory ceiling (`CappedAllocator`), Rayon worker-thread cap,
//! and OS kernel ceilings (Unix `setrlimit`, Windows Job Object commit-memory limit).

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicUsize, Ordering};

/// Exit code emitted when the hard memory ceiling is tripped.
pub const MEMORY_LIMIT_EXIT_CODE: i32 = 137;

static LIVE_BYTES: AtomicUsize = AtomicUsize::new(0);
static PEAK_BYTES: AtomicUsize = AtomicUsize::new(0);
static LIMIT_BYTES: AtomicUsize = AtomicUsize::new(usize::MAX);

pub struct CappedAllocator;

#[global_allocator]
static ALLOCATOR: CappedAllocator = CappedAllocator;

#[inline]
fn record_peak(current: usize) {
    let mut peak = PEAK_BYTES.load(Ordering::Relaxed);
    while current > peak {
        match PEAK_BYTES.compare_exchange_weak(peak, current, Ordering::Relaxed, Ordering::Relaxed) {
            Ok(_) => break,
            Err(actual) => peak = actual,
        }
    }
}

#[cold]
#[inline(never)]
fn abort_memory_limit(requested: usize, limit: usize) -> ! {
    // Write a short fixed message directly to stderr without heap allocation, then exit immediately.
    let mut buf = [0u8; 160];
    let msg = format_oom_line(&mut buf, requested, limit);
    write_stderr_raw(msg);
    terminate_immediately(MEMORY_LIMIT_EXIT_CODE);
}

fn format_oom_line(buf: &mut [u8; 160], requested: usize, limit: usize) -> &[u8] {
    let mut pos = 0usize;
    let mut push = |bytes: &[u8]| {
        let take = bytes.len().min(buf.len().saturating_sub(pos));
        buf[pos..pos + take].copy_from_slice(&bytes[..take]);
        pos += take;
    };
    push(b"OSC_HARD_MEMORY_LIMIT: requested ");
    let mut num = [0u8; 24];
    push(fmt_usize(requested, &mut num));
    push(b" bytes exceeds ceiling ");
    push(fmt_usize(limit, &mut num));
    push(b" bytes\n");
    &buf[..pos]
}

fn fmt_usize(mut value: usize, buf: &mut [u8; 24]) -> &[u8] {
    if value == 0 {
        buf[23] = b'0';
        return &buf[23..];
    }
    let mut idx = 24;
    while value > 0 && idx > 0 {
        idx -= 1;
        buf[idx] = b'0' + (value % 10) as u8;
        value /= 10;
    }
    &buf[idx..]
}

#[cfg(unix)]
fn write_stderr_raw(bytes: &[u8]) {
    unsafe {
        let _ = libc::write(2, bytes.as_ptr().cast(), bytes.len());
    }
}

#[cfg(unix)]
fn terminate_immediately(code: i32) -> ! {
    unsafe { libc::_exit(code) }
}

#[cfg(windows)]
fn write_stderr_raw(bytes: &[u8]) {
    const STD_ERROR_HANDLE: u32 = 0xFFFF_FFF4;
    unsafe extern "system" {
        fn GetStdHandle(n_std_handle: u32) -> *mut core::ffi::c_void;
        fn WriteFile(
            h_file: *mut core::ffi::c_void,
            lp_buffer: *const u8,
            n_number_of_bytes_to_write: u32,
            lp_number_of_bytes_written: *mut u32,
            lp_overlapped: *mut core::ffi::c_void,
        ) -> i32;
    }
    unsafe {
        let h = GetStdHandle(STD_ERROR_HANDLE);
        if !h.is_null() {
            let mut written: u32 = 0;
            let _ = WriteFile(h, bytes.as_ptr(), bytes.len() as u32, &mut written, core::ptr::null_mut());
        }
    }
}

#[cfg(windows)]
fn terminate_immediately(code: i32) -> ! {
    unsafe extern "system" {
        fn GetCurrentProcess() -> *mut core::ffi::c_void;
        fn TerminateProcess(h_process: *mut core::ffi::c_void, u_exit_code: u32) -> i32;
    }
    unsafe {
        TerminateProcess(GetCurrentProcess(), code as u32);
    }
    std::process::abort()
}

unsafe impl GlobalAlloc for CappedAllocator {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        let size = layout.size();
        let limit = LIMIT_BYTES.load(Ordering::Relaxed);
        if limit != usize::MAX {
            let prev = LIVE_BYTES.fetch_add(size, Ordering::Relaxed);
            let next = prev.saturating_add(size);
            if next > limit {
                LIVE_BYTES.fetch_sub(size, Ordering::Relaxed);
                abort_memory_limit(next, limit);
            }
            record_peak(next);
        } else {
            let next = LIVE_BYTES.fetch_add(size, Ordering::Relaxed).saturating_add(size);
            record_peak(next);
        }
        let ptr = unsafe { System.alloc(layout) };
        if ptr.is_null() {
            LIVE_BYTES.fetch_sub(size, Ordering::Relaxed);
        }
        ptr
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        unsafe { System.dealloc(ptr, layout) };
        LIVE_BYTES.fetch_sub(layout.size(), Ordering::Relaxed);
    }

    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        let size = layout.size();
        let limit = LIMIT_BYTES.load(Ordering::Relaxed);
        if limit != usize::MAX {
            let prev = LIVE_BYTES.fetch_add(size, Ordering::Relaxed);
            let next = prev.saturating_add(size);
            if next > limit {
                LIVE_BYTES.fetch_sub(size, Ordering::Relaxed);
                abort_memory_limit(next, limit);
            }
            record_peak(next);
        } else {
            let next = LIVE_BYTES.fetch_add(size, Ordering::Relaxed).saturating_add(size);
            record_peak(next);
        }
        let ptr = unsafe { System.alloc_zeroed(layout) };
        if ptr.is_null() {
            LIVE_BYTES.fetch_sub(size, Ordering::Relaxed);
        }
        ptr
    }

    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, new_size: usize) -> *mut u8 {
        let old_size = layout.size();
        let limit = LIMIT_BYTES.load(Ordering::Relaxed);
        if new_size > old_size {
            let delta = new_size - old_size;
            let prev = LIVE_BYTES.fetch_add(delta, Ordering::Relaxed);
            let next = prev.saturating_add(delta);
            if limit != usize::MAX && next > limit {
                LIVE_BYTES.fetch_sub(delta, Ordering::Relaxed);
                abort_memory_limit(next, limit);
            }
            record_peak(next);
        } else {
            LIVE_BYTES.fetch_sub(old_size - new_size, Ordering::Relaxed);
        }
        let new_ptr = unsafe { System.realloc(ptr, layout, new_size) };
        if new_ptr.is_null() {
            if new_size > old_size {
                LIVE_BYTES.fetch_sub(new_size - old_size, Ordering::Relaxed);
            } else {
                LIVE_BYTES.fetch_add(old_size - new_size, Ordering::Relaxed);
            }
        }
        new_ptr
    }
}

/// Arm the portable Rust heap ceiling before executing the flow.
pub fn arm_heap_ceiling(max_memory_bytes: usize) {
    let baseline = LIVE_BYTES.load(Ordering::Relaxed);
    // Keep the requested budget strictly bounded (minimum 16 MiB so the engine can initialize).
    let budget = max_memory_bytes.max(16 * 1024 * 1024);
    let ceiling = baseline.saturating_add(budget);
    LIMIT_BYTES.store(ceiling, Ordering::SeqCst);
}

pub fn peak_rust_heap_bytes() -> usize {
    PEAK_BYTES.load(Ordering::Relaxed)
}

/// Configure Rayon's global worker pool so heavy voxelization/SDF calls cannot saturate all cores.
pub fn configure_rayon_threads(max_threads: usize) -> usize {
    let clamped = max_threads.clamp(1, 16);
    let _ = rayon::ThreadPoolBuilder::new()
        .num_threads(clamped)
        .thread_name(|idx| format!("flow-worker-{idx}"))
        .build_global();
    rayon::current_num_threads()
}

/// Apply OS kernel resource limits to the current `flow-runner` process.
/// Returns a short description of the OS enforcement layer applied.
pub fn apply_os_limits(timeout_ms: u64, max_memory_bytes: usize) -> &'static str {
    arm_heap_ceiling(max_memory_bytes);
    apply_platform_limits(timeout_ms, max_memory_bytes)
}

#[cfg(unix)]
fn set_rlimit_clamped(resource: libc::c_int, value: u64) {
    unsafe {
        let mut current = libc::rlimit {
            rlim_cur: 0,
            rlim_max: 0,
        };
        if libc::getrlimit(resource as _, &mut current) == 0 {
            let target = (value as libc::rlim_t).min(current.rlim_max);
            let next = libc::rlimit {
                rlim_cur: target,
                rlim_max: target,
            };
            let _ = libc::setrlimit(resource as _, &next);
        }
    }
}

#[cfg(target_os = "linux")]
fn apply_platform_limits(timeout_ms: u64, max_memory_bytes: usize) -> &'static str {
    let cpu_secs = (timeout_ms / 1000).saturating_add(4).max(2);
    set_rlimit_clamped(libc::RLIMIT_CPU as _, cpu_secs);
    set_rlimit_clamped(libc::RLIMIT_FSIZE as _, 64 * 1024 * 1024);
    set_rlimit_clamped(libc::RLIMIT_NOFILE as _, 128);
    set_rlimit_clamped(libc::RLIMIT_CORE as _, 0);
    // Virtual address ceiling (heap budget + headroom for static binary, stacks, and QuickJS arenas).
    let as_bytes = (max_memory_bytes as u64).saturating_add(256 * 1024 * 1024);
    set_rlimit_clamped(libc::RLIMIT_AS as _, as_bytes);
    "linux:rlimit_as+rlimit_cpu+capped_alloc"
}

#[cfg(all(unix, not(target_os = "linux")))]
fn apply_platform_limits(timeout_ms: u64, _max_memory_bytes: usize) -> &'static str {
    let cpu_secs = (timeout_ms / 1000).saturating_add(4).max(2);
    set_rlimit_clamped(libc::RLIMIT_CPU as _, cpu_secs);
    set_rlimit_clamped(libc::RLIMIT_FSIZE as _, 64 * 1024 * 1024);
    set_rlimit_clamped(libc::RLIMIT_NOFILE as _, 128);
    set_rlimit_clamped(libc::RLIMIT_CORE as _, 0);
    "macos:rlimit_cpu+capped_alloc"
}

#[cfg(windows)]
fn apply_platform_limits(_timeout_ms: u64, max_memory_bytes: usize) -> &'static str {
    // Apply a Win32 Job Object with JOB_OBJECT_LIMIT_PROCESS_MEMORY + KILL_ON_JOB_CLOSE.
    const JOB_OBJECT_EXTENDED_LIMIT_INFORMATION_CLASS: u32 = 9;
    const JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE: u32 = 0x0000_2000;
    const JOB_OBJECT_LIMIT_PROCESS_MEMORY: u32 = 0x0000_0100;

    #[repr(C)]
    #[derive(Default)]
    struct IoCounters {
        read_operation_count: u64,
        write_operation_count: u64,
        other_operation_count: u64,
        read_transfer_count: u64,
        write_transfer_count: u64,
        other_transfer_count: u64,
    }

    #[repr(C)]
    #[derive(Default)]
    struct JobObjectBasicLimitInformation {
        per_process_user_time_limit: i64,
        per_job_user_time_limit: i64,
        limit_flags: u32,
        minimum_working_set_size: usize,
        maximum_working_set_size: usize,
        active_process_limit: u32,
        affinity: usize,
        priority_class: u32,
        scheduling_class: u32,
    }

    #[repr(C)]
    #[derive(Default)]
    struct JobObjectExtendedLimitInformation {
        basic_limit_information: JobObjectBasicLimitInformation,
        io_info: IoCounters,
        process_memory_limit: usize,
        job_memory_limit: usize,
        peak_process_memory_used: usize,
        peak_job_memory_used: usize,
    }

    unsafe extern "system" {
        fn CreateJobObjectW(
            lp_job_attributes: *mut core::ffi::c_void,
            lp_name: *const u16,
        ) -> *mut core::ffi::c_void;
        fn SetInformationJobObject(
            h_job: *mut core::ffi::c_void,
            job_object_information_class: u32,
            lp_job_object_information: *const core::ffi::c_void,
            cb_job_object_information_length: u32,
        ) -> i32;
        fn AssignProcessToJobObject(
            h_job: *mut core::ffi::c_void,
            h_process: *mut core::ffi::c_void,
        ) -> i32;
        fn GetCurrentProcess() -> *mut core::ffi::c_void;
    }

    unsafe {
        let job = CreateJobObjectW(core::ptr::null_mut(), core::ptr::null());
        if !job.is_null() {
            let mut info = JobObjectExtendedLimitInformation::default();
            info.basic_limit_information.limit_flags =
                JOB_OBJECT_LIMIT_PROCESS_MEMORY | JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            // Allow 64 MiB headroom for binary image + thread stacks + QuickJS runtime overhead.
            info.process_memory_limit = max_memory_bytes.saturating_add(64 * 1024 * 1024);
            let ok_set = SetInformationJobObject(
                job,
                JOB_OBJECT_EXTENDED_LIMIT_INFORMATION_CLASS,
                (&info as *const JobObjectExtendedLimitInformation).cast(),
                core::mem::size_of::<JobObjectExtendedLimitInformation>() as u32,
            );
            if ok_set != 0 {
                let ok_assign = AssignProcessToJobObject(job, GetCurrentProcess());
                if ok_assign != 0 {
                    // Keep handle open for the process lifetime so the job limits remain active.
                    return "windows:job_memory+capped_alloc";
                }
            }
        }
    }
    "windows:capped_alloc"
}
