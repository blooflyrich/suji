//! 纯内容哈希工具：数据层用它判断笔记/图片是否需要传输，不感知任何网络概念。

use sha2::{Digest, Sha256};
use std::{
    collections::HashMap,
    fs,
    io::{self, Read},
    path::{Path, PathBuf},
    sync::{OnceLock, RwLock},
    time::{Duration, SystemTime, UNIX_EPOCH},
};

const HEX_LOWER: &[u8; 16] = b"0123456789abcdef";
const STREAM_BUF_BYTES: usize = 64 * 1024;
const MAX_HASH_CACHE_ENTRIES: usize = 4096;
/// 小文件（≤ 64 KB）在刚写入的 200ms 窗口内跳过 mtime 缓存命中，
/// 避免在粗粒度文件系统时钟（如 ext4 4ms tick）下同长度原地覆写读到旧哈希。
const RECENT_MTIME_GUARD: Duration = Duration::from_millis(200);
const SMALL_FILE_GUARD_BYTES: u64 = 64 * 1024;

#[derive(Clone)]
struct CachedFileHash {
    len: u64,
    modified_ns: u128,
    hash: String,
}

fn file_hash_cache() -> &'static RwLock<HashMap<PathBuf, CachedFileHash>> {
    static CACHE: OnceLock<RwLock<HashMap<PathBuf, CachedFileHash>>> = OnceLock::new();
    CACHE.get_or_init(|| RwLock::new(HashMap::new()))
}

fn system_time_ns(time: SystemTime) -> u128 {
    time.duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0)
}

/// 零 `format!` 分配的小写十六进制编码。
pub fn encode_hex_lower(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for &byte in bytes {
        out.push(HEX_LOWER[(byte >> 4) as usize] as char);
        out.push(HEX_LOWER[(byte & 0x0f) as usize] as char);
    }
    out
}

/// 计算字节序列的 SHA-256，返回小写十六进制字符串（64 字符）。
pub fn sha256_hex(bytes: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    encode_hex_lower(&hasher.finalize())
}

/// 64 KB 分块流式计算文件 SHA-256，避免将大图片/录音整文件读入内存。
pub fn sha256_file_streaming(path: &Path) -> io::Result<(String, u64)> {
    let mut file = fs::File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; STREAM_BUF_BYTES];
    let mut total = 0u64;
    loop {
        let read = file.read(&mut buf)?;
        if read == 0 {
            break;
        }
        hasher.update(&buf[..read]);
        total += read as u64;
    }
    Ok((encode_hex_lower(&hasher.finalize()), total))
}

/// 带 `(len, mtime_ns)` 校验的文件 SHA-256 缓存查询；未命中时流式计算并写回缓存。
pub fn sha256_file_cached(path: &Path) -> io::Result<(String, u64)> {
    let meta = fs::metadata(path)?;
    let len = meta.len();
    let modified = meta.modified().ok();
    let modified_ns = modified.map(system_time_ns).unwrap_or(0);
    let can_use_cache = modified.is_some_and(|m| {
        if len > SMALL_FILE_GUARD_BYTES {
            return true;
        }
        SystemTime::now()
            .duration_since(m)
            .map(|age| age >= RECENT_MTIME_GUARD)
            .unwrap_or(false)
    });

    if can_use_cache {
        if let Ok(cache) = file_hash_cache().read() {
            if let Some(entry) = cache.get(path) {
                if entry.len == len && entry.modified_ns == modified_ns {
                    return Ok((entry.hash.clone(), entry.len));
                }
            }
        }
    }

    let (hash, actual_len) = sha256_file_streaming(path)?;
    if modified.is_some() && actual_len == len {
        if let Ok(mut cache) = file_hash_cache().write() {
            if cache.len() >= MAX_HASH_CACHE_ENTRIES && !cache.contains_key(path) {
                cache.clear();
            }
            cache.insert(
                path.to_path_buf(),
                CachedFileHash {
                    len,
                    modified_ns,
                    hash: hash.clone(),
                },
            );
        }
    }
    Ok((hash, actual_len))
}

/// 文件被本进程覆写或删除后主动失效其哈希缓存。
pub fn invalidate_file_hash(path: &Path) {
    if let Ok(mut cache) = file_hash_cache().write() {
        cache.remove(path);
    }
}

/// 笔记正文（Markdown 文本）的内容哈希。
pub fn content_hash(text: &str) -> String {
    sha256_hex(text.as_bytes())
}

/// 附件的 content hash —— 与笔记正文使用同一哈希空间，便于增量同步判重。
pub fn attachment_hash(bytes: &[u8]) -> String {
    sha256_hex(bytes)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sha256_matches_known_vectors() {
        assert_eq!(
            sha256_hex(b"abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        assert_eq!(
            sha256_hex(b""),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
    }

    #[test]
    fn content_hash_is_deterministic_and_sensitive() {
        let a = content_hash("你好，花笺\n# 标题");
        assert_eq!(a.len(), 64);
        assert_eq!(a, content_hash("你好，花笺\n# 标题"));
        assert_ne!(a, content_hash("你好，花笺\n# 标题。"));
    }

    #[test]
    fn attachment_hash_uses_same_space_as_content_hash() {
        let bytes = b"\x89PNG\r\n\x1a\n fake data";
        assert_eq!(attachment_hash(bytes), sha256_hex(bytes));
    }

    #[test]
    fn streaming_and_cached_file_hash_match_and_invalidate() {
        let path = std::env::temp_dir().join(format!(
            "suji-hash-test-{}-{}.bin",
            std::process::id(),
            uuid::Uuid::new_v4().simple()
        ));
        let payload = vec![0xABu8; 150_000];
        fs::write(&path, &payload).unwrap();
        let expected = sha256_hex(&payload);
        let (h1, s1) = sha256_file_streaming(&path).unwrap();
        assert_eq!(h1, expected);
        assert_eq!(s1, payload.len() as u64);
        let (h2, s2) = sha256_file_cached(&path).unwrap();
        assert_eq!(h2, expected);
        assert_eq!(s2, payload.len() as u64);
        let (h3, s3) = sha256_file_cached(&path).unwrap();
        assert_eq!(h3, expected);
        assert_eq!(s3, payload.len() as u64);

        let updated = vec![0xCDu8; 150_000];
        fs::write(&path, &updated).unwrap();
        invalidate_file_hash(&path);
        let (h4, _) = sha256_file_cached(&path).unwrap();
        assert_eq!(h4, sha256_hex(&updated));
        let _ = fs::remove_file(&path);
    }
}
