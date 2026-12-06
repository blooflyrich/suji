//! 本地音频附件 Blob URL 缓存层（v3.0.0）：
//!
//! Android WebView 与部分桌面 WebView 通过 `asset://` 自定义协议播放录音时，
//! 对 HTTP Range 206 与 WebM 未知时长 seek 支持不佳，极易在点击播放时卡在 `0:00`。
//! 本模块统一经 Rust `attachments_get` 读取原始字节并转为内存 Blob URL（LRU 缓存），
//! 同时在元数据时长缺失时用 `AudioContext.decodeAudioData` 纯内存读取真实时长，
//! 彻底告别 `currentTime = 1e7` 探测导致的解码器死锁。

import { getAttachment } from "../imageEditor/api";

export interface CachedAudioEntry {
  url: string;
  durationSec: number | null;
}

const MAX_CACHE_ENTRIES = 48;
const cache = new Map<string, CachedAudioEntry>();
const inflight = new Map<string, Promise<CachedAudioEntry | null>>();

function mimeFromRef(ref: string): string {
  const clean = ref.split(/[?#]/)[0]?.toLowerCase() ?? "";
  if (clean.endsWith(".m4a") || clean.endsWith(".mp4")) return "audio/mp4";
  if (clean.endsWith(".mp3")) return "audio/mpeg";
  if (clean.endsWith(".ogg") || clean.endsWith(".opus")) return "audio/ogg";
  if (clean.endsWith(".wav")) return "audio/wav";
  if (clean.endsWith(".aac")) return "audio/aac";
  return "audio/webm";
}

export function normalizeLocalAudioRef(rawSrc?: string | null): string | null {
  if (!rawSrc) return null;
  const trimmed = rawSrc.trim();
  if (!trimmed) return null;
  if (/^(https?:|data:|blob:)/i.test(trimmed)) return null;
  const noLeading = trimmed.replace(/^\/+/, "");
  if (noLeading.startsWith("audio/") || noLeading.startsWith("attachments/")) {
    return noLeading;
  }
  return null;
}

async function decodeDurationFromBytes(bytes: Uint8Array): Promise<number | null> {
  if (typeof window === "undefined") return null;
  const AudioCtx =
    window.AudioContext ||
    (window as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext;
  if (!AudioCtx) return null;
  let ctx: AudioContext | null = null;
  try {
    ctx = new AudioCtx();
    // 拷贝一份独立 ArrayBuffer，避免 decodeAudioData detach 原始缓存
    const copy = bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
    const decoded = await ctx.decodeAudioData(copy);
    if (Number.isFinite(decoded.duration) && decoded.duration > 0) {
      return decoded.duration;
    }
    return null;
  } catch {
    return null;
  } finally {
    if (ctx) {
      void ctx.close().catch(() => {});
    }
  }
}

export function peekLocalAudioBlob(rawSrc: string): CachedAudioEntry | null {
  const normalized = normalizeLocalAudioRef(rawSrc);
  if (!normalized) return null;
  return cache.get(normalized) ?? null;
}

export async function loadLocalAudioBlob(rawSrc: string): Promise<CachedAudioEntry | null> {
  const normalized = normalizeLocalAudioRef(rawSrc);
  if (!normalized) return null;

  const hit = cache.get(normalized);
  if (hit) {
    // LRU 刷新位置
    cache.delete(normalized);
    cache.set(normalized, hit);
    return hit;
  }

  const pending = inflight.get(normalized);
  if (pending) return pending;

  const task = (async (): Promise<CachedAudioEntry | null> => {
    try {
      const bytes = await getAttachment(normalized);
      if (!bytes || bytes.length === 0) return null;
      const mime = mimeFromRef(normalized);
      const blob = new Blob([bytes.slice()], { type: mime });
      const url = URL.createObjectURL(blob);
      const durationSec = await decodeDurationFromBytes(bytes);
      const entry: CachedAudioEntry = { url, durationSec };

      if (cache.size >= MAX_CACHE_ENTRIES) {
        const oldestKey = cache.keys().next().value;
        if (oldestKey) {
          const oldest = cache.get(oldestKey);
          cache.delete(oldestKey);
          if (oldest) URL.revokeObjectURL(oldest.url);
        }
      }
      cache.set(normalized, entry);
      return entry;
    } catch {
      return null;
    } finally {
      inflight.delete(normalized);
    }
  })();

  inflight.set(normalized, task);
  return task;
}
