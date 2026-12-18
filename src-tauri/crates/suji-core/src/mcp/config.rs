//! MCP 配置（`config_dir/mcp.json`）、运行态探测（`config_dir/mcp-runtime.json`）与客户端配置生成。

use std::{
    fs,
    path::{Path, PathBuf},
};

use chrono::Utc;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use uuid::Uuid;

use crate::{
    json_io::write_json_atomic,
    services::notes::{is_valid_category_path, sanitize_single_tag, strip_utf8_bom, AppError},
};

pub const DEFAULT_MCP_PORT: u16 = 17325;
pub const MCP_PORT_FALLBACK_OFFSET: u16 = 10;
pub const MCP_CONFIG_FILE_NAME: &str = "mcp.json";
pub const MCP_RUNTIME_FILE_NAME: &str = "mcp-runtime.json";
pub const MCP_PROTOCOL_VERSION: &str = "2025-03-26";
pub const DEFAULT_WRITE_TAG: &str = "AI整理";

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum McpMode {
    #[default]
    Readonly,
    SafeWrite,
}

impl McpMode {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Readonly => "readonly",
            Self::SafeWrite => "safe_write",
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct McpConfig {
    #[serde(default)]
    pub enabled: bool,
    #[serde(default)]
    pub mode: McpMode,
    #[serde(default)]
    pub allow_masked: bool,
    #[serde(default)]
    pub default_write_category: String,
    #[serde(default = "default_write_tag_value")]
    pub default_write_tag: String,
    #[serde(default = "default_mcp_port")]
    pub port: u16,
    #[serde(default)]
    pub token: String,
}

fn default_write_tag_value() -> String {
    DEFAULT_WRITE_TAG.to_string()
}

fn default_mcp_port() -> u16 {
    DEFAULT_MCP_PORT
}

impl Default for McpConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            mode: McpMode::Readonly,
            allow_masked: false,
            default_write_category: String::new(),
            default_write_tag: DEFAULT_WRITE_TAG.to_string(),
            port: DEFAULT_MCP_PORT,
            token: String::new(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct McpRuntimeInfo {
    pub pid: u32,
    pub host: String,
    pub port: u16,
    pub endpoint: String,
    pub started_at_ms: i64,
    pub protocol_version: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct McpClientConfigs {
    pub antigravity: serde_json::Value,
    pub claude_desktop: serde_json::Value,
    pub cursor: serde_json::Value,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct McpClientConfigBundle {
    pub endpoint: String,
    pub mcp_binary_path: String,
    pub mcp_binary_exists: bool,
    pub stdio_snippet: serde_json::Value,
    pub http_snippet: serde_json::Value,
    pub clients: McpClientConfigs,
}

pub fn mcp_config_path(config_dir: &Path) -> PathBuf {
    config_dir.join(MCP_CONFIG_FILE_NAME)
}

pub fn mcp_runtime_path(config_dir: &Path) -> PathBuf {
    config_dir.join(MCP_RUNTIME_FILE_NAME)
}

/// 生成 64 位小写十六进制加密随机 Bearer Token（使用 4 组 OS CSPRNG UUID v4 混合摘要）。
pub fn generate_mcp_token() -> String {
    let mut hasher = Sha256::new();
    for _ in 0..4 {
        hasher.update(Uuid::new_v4().as_bytes());
    }
    let digest = hasher.finalize();
    let mut hex = String::with_capacity(64);
    for byte in digest {
        use std::fmt::Write as _;
        let _ = write!(&mut hex, "{byte:02x}");
    }
    hex
}

/// 常量时间字节比较（防 Bearer Token 时序侧信道）。
pub fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    let max_len = a.len().max(b.len());
    let mut diff = a.len() ^ b.len();
    for i in 0..max_len {
        let ab = *a.get(i).unwrap_or(&0);
        let bb = *b.get(i).unwrap_or(&0);
        diff |= (ab ^ bb) as usize;
    }
    diff == 0
}

pub fn normalize_write_category(raw: &str) -> Result<String, AppError> {
    let trimmed = raw.trim().trim_matches('/');
    if trimmed.is_empty() {
        return Ok(String::new());
    }
    if !is_valid_category_path(trimmed) {
        return Err(AppError::new(
            "invalidMcpCategory",
            format!("非法的默认写入分类路径: {raw:?}"),
        ));
    }
    Ok(trimmed.to_string())
}

pub fn normalize_write_tag(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    sanitize_single_tag(trimmed).unwrap_or_default()
}

/// 读取本机 `mcp.json`；文件不存在时返回默认值且不写盘。
pub fn load_mcp_config(config_dir: &Path) -> Result<McpConfig, AppError> {
    let path = mcp_config_path(config_dir);
    if !path.is_file() {
        return Ok(McpConfig::default());
    }
    let raw = fs::read_to_string(&path)?;
    let mut cfg: McpConfig = serde_json::from_str(strip_utf8_bom(&raw))?;
    if cfg.port == 0 {
        cfg.port = DEFAULT_MCP_PORT;
    }
    cfg.default_write_category = cfg
        .default_write_category
        .trim()
        .trim_matches('/')
        .to_string();
    cfg.default_write_tag = normalize_write_tag(&cfg.default_write_tag);
    Ok(cfg)
}

/// 校验并原子保存 `mcp.json`；首次启用且 token 为空时自动生成 64-hex CSPRNG Token。
pub fn save_mcp_config(config_dir: &Path, mut config: McpConfig) -> Result<McpConfig, AppError> {
    if config.port == 0 {
        config.port = DEFAULT_MCP_PORT;
    }
    if config.port < 1024 {
        return Err(AppError::new(
            "invalidMcpPort",
            format!(
                "MCP 监听端口 {} 非法，必须处于 1024..=65535 之间",
                config.port
            ),
        ));
    }
    config.default_write_category = normalize_write_category(&config.default_write_category)?;
    config.default_write_tag = normalize_write_tag(&config.default_write_tag);
    config.token = config.token.trim().to_string();
    if config.enabled && config.token.is_empty() {
        config.token = generate_mcp_token();
    }

    let path = mcp_config_path(config_dir);
    write_json_atomic(&path, &config)?;
    restrict_private_file_permissions(&path);
    Ok(config)
}

/// 轮换新的随机 Token 并原子持久化到 `mcp.json`。
pub fn regenerate_mcp_token(config_dir: &Path) -> Result<McpConfig, AppError> {
    let mut config = load_mcp_config(config_dir)?;
    config.token = generate_mcp_token();
    save_mcp_config(config_dir, config)
}

pub fn write_runtime_info(config_dir: &Path, port: u16) -> Result<McpRuntimeInfo, AppError> {
    let info = McpRuntimeInfo {
        pid: std::process::id(),
        host: "127.0.0.1".to_string(),
        port,
        endpoint: format!("http://127.0.0.1:{port}/mcp"),
        started_at_ms: Utc::now().timestamp_millis(),
        protocol_version: MCP_PROTOCOL_VERSION.to_string(),
    };
    let path = mcp_runtime_path(config_dir);
    write_json_atomic(&path, &info)?;
    restrict_private_file_permissions(&path);
    Ok(info)
}

pub fn read_runtime_info(config_dir: &Path) -> Option<McpRuntimeInfo> {
    let path = mcp_runtime_path(config_dir);
    let raw = fs::read_to_string(&path).ok()?;
    let info: McpRuntimeInfo = serde_json::from_str(strip_utf8_bom(&raw)).ok()?;
    if info.port == 0 || info.host != "127.0.0.1" {
        return None;
    }
    Some(info)
}

pub fn remove_runtime_info_if_pid_matches(config_dir: &Path, pid: u32) {
    let path = mcp_runtime_path(config_dir);
    if !path.is_file() {
        return;
    }
    if let Some(info) = read_runtime_info(config_dir) {
        if info.pid != pid {
            return;
        }
    }
    let _ = fs::remove_file(path);
}

pub fn remove_runtime_info(config_dir: &Path) {
    let _ = fs::remove_file(mcp_runtime_path(config_dir));
}

pub fn default_mcp_binary_name() -> &'static str {
    if cfg!(windows) {
        "suji-mcp.exe"
    } else {
        "suji-mcp"
    }
}

/// 推算同目录下 `suji-mcp` 独立控制台可执行文件路径。
pub fn resolve_companion_mcp_binary() -> PathBuf {
    let bin_name = default_mcp_binary_name();
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            return dir.join(bin_name);
        }
    }
    PathBuf::from(bin_name)
}

/// 构造供桌面设置面板一键复制的 Antigravity / Claude Desktop / Cursor 配置片段。
pub fn build_client_config_bundle(
    config: &McpConfig,
    active_port: Option<u16>,
    mcp_binary_path: Option<&Path>,
) -> McpClientConfigBundle {
    let port = active_port.unwrap_or_else(|| {
        if config.port == 0 {
            DEFAULT_MCP_PORT
        } else {
            config.port
        }
    });
    let endpoint = format!("http://127.0.0.1:{port}/mcp");
    let resolved_bin = mcp_binary_path
        .map(Path::to_path_buf)
        .unwrap_or_else(resolve_companion_mcp_binary);
    let mcp_binary_exists = resolved_bin.is_file();
    let mcp_binary_str = resolved_bin.to_string_lossy().to_string();

    let token_display = if config.token.is_empty() {
        "<ENABLE_MCP_TO_GENERATE_TOKEN>"
    } else {
        config.token.as_str()
    };

    let stdio_snippet = serde_json::json!({
        "command": mcp_binary_str,
        "args": []
    });
    let http_snippet = serde_json::json!({
        "url": endpoint,
        "headers": {
            "Authorization": format!("Bearer {token_display}")
        }
    });

    let antigravity = serde_json::json!({
        "mcpServers": {
            "suji": {
                "serverUrl": endpoint,
                "headers": {
                    "Authorization": format!("Bearer {token_display}")
                }
            }
        }
    });
    let claude_desktop = serde_json::json!({
        "mcpServers": {
            "suji": stdio_snippet.clone()
        }
    });
    let cursor = serde_json::json!({
        "mcpServers": {
            "suji": http_snippet.clone()
        }
    });

    McpClientConfigBundle {
        endpoint,
        mcp_binary_path: mcp_binary_str,
        mcp_binary_exists,
        stdio_snippet,
        http_snippet,
        clients: McpClientConfigs {
            antigravity,
            claude_desktop,
            cursor,
        },
    }
}

#[cfg(unix)]
fn restrict_private_file_permissions(path: &Path) {
    use std::os::unix::fs::PermissionsExt;
    if let Ok(meta) = fs::metadata(path) {
        let mut perms = meta.permissions();
        perms.set_mode(0o600);
        let _ = fs::set_permissions(path, perms);
    }
}

#[cfg(not(unix))]
fn restrict_private_file_permissions(_path: &Path) {}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "suji-mcp-config-{tag}-{}-{}",
            std::process::id(),
            Uuid::new_v4().simple()
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn default_config_and_token_generation_and_persistence() {
        let dir = temp_dir("persist");
        let loaded = load_mcp_config(&dir).unwrap();
        assert!(!loaded.enabled);
        assert_eq!(loaded.mode, McpMode::Readonly);
        assert!(!loaded.allow_masked);
        assert_eq!(loaded.port, DEFAULT_MCP_PORT);
        assert_eq!(loaded.default_write_tag, DEFAULT_WRITE_TAG);
        assert!(!mcp_config_path(&dir).exists());

        let saved = save_mcp_config(
            &dir,
            McpConfig {
                enabled: true,
                mode: McpMode::SafeWrite,
                allow_masked: false,
                default_write_category: "/工作/AI/".into(),
                default_write_tag: "#AI整理".into(),
                port: 17325,
                token: String::new(),
            },
        )
        .unwrap();
        assert_eq!(saved.token.len(), 64);
        assert!(saved.token.bytes().all(|b| b.is_ascii_hexdigit()));
        assert_eq!(saved.default_write_category, "工作/AI");
        assert_eq!(saved.default_write_tag, "AI整理");

        let rotated = regenerate_mcp_token(&dir).unwrap();
        assert_ne!(rotated.token, saved.token);
        assert_eq!(rotated.token.len(), 64);

        let err = save_mcp_config(
            &dir,
            McpConfig {
                port: 80,
                ..Default::default()
            },
        )
        .unwrap_err();
        assert_eq!(err.code, "invalidMcpPort");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn runtime_info_pid_cleanup_and_constant_time_eq() {
        let dir = temp_dir("runtime");
        let info = write_runtime_info(&dir, 17329).unwrap();
        assert_eq!(info.endpoint, "http://127.0.0.1:17329/mcp");
        assert!(read_runtime_info(&dir).is_some());

        remove_runtime_info_if_pid_matches(&dir, info.pid + 1);
        assert!(read_runtime_info(&dir).is_some());

        remove_runtime_info_if_pid_matches(&dir, info.pid);
        assert!(read_runtime_info(&dir).is_none());

        assert!(constant_time_eq(b"abcdef", b"abcdef"));
        assert!(!constant_time_eq(b"abcdef", b"abcdeg"));
        assert!(!constant_time_eq(b"abcdef", b"abcde"));
        let _ = fs::remove_dir_all(&dir);
    }
}
