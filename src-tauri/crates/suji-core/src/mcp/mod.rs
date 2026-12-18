//! Suji 本地 MCP Server 核心模块（v5.0+）。
//!
//! 包含：
//! - `config`: `mcp.json` / `mcp-runtime.json` 持久化、CSPRNG Token、客户端配置片段；
//! - `policy`: 不可绕过硬编码隐私阀门（`vault` 物理不可见、`masked` 脱敏）；
//! - `audit`: `data_dir/sync/mcp-audit.log` 滚动审计日志；
//! - `tools`: 13 个 MCP 工具实现与修改前强制快照事务护栏；
//! - `protocol`: MCP JSON-RPC 2.0 分发与响应构造；
//! - `SujiDataLockGuard`: `data_dir/sync/.suji.lock` 跨进程排他文件锁。

pub mod audit;
pub mod config;
pub mod policy;
pub mod protocol;
pub mod tools;

pub use audit::{McpAuditEntry, McpAuditLog, MCP_AUDIT_MAX_BYTES};
pub use config::{
    build_client_config_bundle, constant_time_eq, default_mcp_binary_name, generate_mcp_token,
    load_mcp_config, mcp_config_path, mcp_runtime_path, read_runtime_info, regenerate_mcp_token,
    remove_runtime_info, remove_runtime_info_if_pid_matches, resolve_companion_mcp_binary,
    save_mcp_config, write_runtime_info, McpClientConfigBundle, McpClientConfigs, McpConfig,
    McpMode, McpRuntimeInfo, DEFAULT_MCP_PORT, DEFAULT_WRITE_TAG, MCP_PORT_FALLBACK_OFFSET,
    MCP_PROTOCOL_VERSION,
};
pub use policy::{McpToolError, PolicyGate, MASKED_PLACEHOLDER};
pub use protocol::{jsonrpc_error, jsonrpc_ok, McpDispatchResult, McpService};
pub use tools::{
    all_tool_names, audit_log_path, call_tool, list_tool_definitions, McpExecContext, McpMutation,
    McpToolDefinition, McpToolOutcome,
};

use std::{
    fs::{self, File, OpenOptions},
    path::{Path, PathBuf},
    time::{Duration, Instant},
};

use crate::services::notes::AppError;

pub const SUJI_LOCK_FILE_NAME: &str = ".suji.lock";

/// 跨进程排他文件锁守卫（`data_dir/sync/.suji.lock`），防止 `suji.exe` 与离线回退模式的
/// `suji-mcp.exe` 并发写入同一笔记库造成 `metadata.json` 竞态覆盖。
pub struct SujiDataLockGuard {
    _file: File,
    #[cfg(target_os = "windows")]
    raw_handle: isize,
    _path: PathBuf,
}

impl SujiDataLockGuard {
    pub fn acquire(data_dir: &Path, timeout: Duration) -> Result<Self, AppError> {
        let sync_dir = data_dir.join("sync");
        fs::create_dir_all(&sync_dir)?;
        let lock_path = sync_dir.join(SUJI_LOCK_FILE_NAME);
        let file = OpenOptions::new()
            .create(true)
            .read(true)
            .write(true)
            .open(&lock_path)?;

        let deadline = Instant::now() + timeout;
        loop {
            match try_lock_exclusive(&file) {
                Ok(()) => {
                    #[cfg(target_os = "windows")]
                    let raw_handle = {
                        use std::os::windows::io::AsRawHandle;
                        file.as_raw_handle() as isize
                    };
                    return Ok(Self {
                        _file: file,
                        #[cfg(target_os = "windows")]
                        raw_handle,
                        _path: lock_path,
                    });
                }
                Err(err) if Instant::now() < deadline => {
                    let _ = err;
                    std::thread::sleep(Duration::from_millis(25));
                }
                Err(err) => {
                    return Err(AppError::new(
                        "lockTimeout",
                        format!("获取笔记库文件锁超时 ({}): {err}", lock_path.display()),
                    ));
                }
            }
        }
    }
}

impl Drop for SujiDataLockGuard {
    fn drop(&mut self) {
        #[cfg(target_os = "windows")]
        {
            use windows_sys::Win32::Foundation::HANDLE;
            use windows_sys::Win32::Storage::FileSystem::UnlockFileEx;
            use windows_sys::Win32::System::IO::OVERLAPPED;
            let mut overlapped: OVERLAPPED = unsafe { std::mem::zeroed() };
            unsafe {
                UnlockFileEx(self.raw_handle as HANDLE, 0, 1, 0, &mut overlapped);
            }
        }
        #[cfg(unix)]
        {
            use std::os::unix::io::AsRawFd;
            unsafe {
                libc::flock(self._file.as_raw_fd(), libc::LOCK_UN);
            }
        }
    }
}

#[cfg(target_os = "windows")]
fn try_lock_exclusive(file: &File) -> std::io::Result<()> {
    use std::os::windows::io::AsRawHandle;
    use windows_sys::Win32::Foundation::HANDLE;
    use windows_sys::Win32::Storage::FileSystem::{
        LockFileEx, LOCKFILE_EXCLUSIVE_LOCK, LOCKFILE_FAIL_IMMEDIATELY,
    };
    use windows_sys::Win32::System::IO::OVERLAPPED;

    let mut overlapped: OVERLAPPED = unsafe { std::mem::zeroed() };
    let ok = unsafe {
        LockFileEx(
            file.as_raw_handle() as HANDLE,
            LOCKFILE_EXCLUSIVE_LOCK | LOCKFILE_FAIL_IMMEDIATELY,
            0,
            1,
            0,
            &mut overlapped,
        )
    };
    if ok != 0 {
        Ok(())
    } else {
        Err(std::io::Error::last_os_error())
    }
}

#[cfg(unix)]
fn try_lock_exclusive(file: &File) -> std::io::Result<()> {
    use std::os::unix::io::AsRawFd;
    let rc = unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) };
    if rc == 0 {
        Ok(())
    } else {
        Err(std::io::Error::last_os_error())
    }
}

#[cfg(not(any(target_os = "windows", unix)))]
fn try_lock_exclusive(_file: &File) -> std::io::Result<()> {
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use uuid::Uuid;

    #[test]
    fn data_lock_guard_blocks_second_holder_until_dropped() {
        let dir = std::env::temp_dir().join(format!(
            "suji-mcp-lock-{}-{}",
            std::process::id(),
            Uuid::new_v4().simple()
        ));
        let g1 = SujiDataLockGuard::acquire(&dir, Duration::from_millis(200)).unwrap();
        let err = SujiDataLockGuard::acquire(&dir, Duration::from_millis(60))
            .err()
            .unwrap();
        assert_eq!(err.code, "lockTimeout");
        drop(g1);

        let g2 = SujiDataLockGuard::acquire(&dir, Duration::from_millis(200)).unwrap();
        drop(g2);
        let _ = fs::remove_dir_all(&dir);
    }
}
