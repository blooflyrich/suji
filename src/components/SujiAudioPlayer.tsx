import { memo, useCallback, useEffect, useId, useRef, useState } from "react";
import {
  loadLocalAudioBlob,
  normalizeLocalAudioRef,
  peekLocalAudioBlob,
} from "../features/media/audioBlobCache";

const PLAY_EVENT = "suji-audio-play";

function formatTime(sec: number): string {
  if (!Number.isFinite(sec) || sec < 0) return "00:00";
  const total = Math.floor(sec);
  const mins = Math.floor(total / 60);
  const rem = total % 60;
  return `${String(mins).padStart(2, "0")}:${String(rem).padStart(2, "0")}`;
}

interface SujiAudioPlayerProps {
  /** 笔记正文中记录的原始音频引用（如 audio/<note_id>/<uuid>.webm） */
  rawSrc: string;
  /** 无法通过 Rust 附件接口读取时的兜底播放地址（如外链或 asset URL） */
  fallbackUrl?: string;
}

/**
 * 素记 v3.0.0「清透宣纸语音条」：
 * - 本地录音统一经 Blob URL 内存解码播放，彻底根治 Markdown 预览点击播放卡在 0:00；
 * - 极简东方液态玻璃造型：竹青圆形播放/暂停键 + 可拖拽柔顺进度条 + 真实时长显示（无倍速干扰）；
 * - 同一页面多条语音互斥播放，点击新一条自动暂停上一条。
 */
export const SujiAudioPlayer = memo(function SujiAudioPlayer({
  rawSrc,
  fallbackUrl,
}: SujiAudioPlayerProps) {
  const playerId = useId();
  const audioRef = useRef<HTMLAudioElement | null>(null);
  const trackRef = useRef<HTMLDivElement | null>(null);
  const scrubbingRef = useRef(false);

  const mountedRef = useRef(true);
  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  const [resolvedUrl, setResolvedUrl] = useState<string>(() => {
    const localRef = normalizeLocalAudioRef(rawSrc);
    if (!localRef) return fallbackUrl || rawSrc || "";
    return peekLocalAudioBlob(localRef)?.url ?? "";
  });
  const [loading, setLoading] = useState<boolean>(false);
  const [loadError, setLoadError] = useState(false);
  const [isPlaying, setIsPlaying] = useState(false);
  const [currentTime, setCurrentTime] = useState(0);
  const [duration, setDuration] = useState<number>(() => {
    const localRef = normalizeLocalAudioRef(rawSrc);
    if (!localRef) return 0;
    return peekLocalAudioBlob(localRef)?.durationSec ?? 0;
  });

  // 源地址变化时仅同步内存缓存命中态，不主动读盘/解码 PCM，点击播放时再按需拉取
  useEffect(() => {
    const localRef = normalizeLocalAudioRef(rawSrc);
    setLoadError(false);
    setIsPlaying(false);
    setCurrentTime(0);
    setLoading(false);

    if (!localRef) {
      setResolvedUrl(fallbackUrl || rawSrc || "");
      setDuration(0);
      return;
    }

    const cached = peekLocalAudioBlob(localRef);
    if (cached) {
      setResolvedUrl(cached.url);
      setDuration(cached.durationSec && cached.durationSec > 0 ? cached.durationSec : 0);
    } else {
      setResolvedUrl("");
      setDuration(0);
    }
  }, [rawSrc, fallbackUrl]);

  // 多条语音互斥播放：别的播放器开始时自动暂停本条
  useEffect(() => {
    const onOtherPlay = (event: Event) => {
      const detail = (event as CustomEvent<string>).detail;
      if (detail === playerId) return;
      const el = audioRef.current;
      if (el && !el.paused) {
        el.pause();
      }
    };
    window.addEventListener(PLAY_EVENT, onOtherPlay);
    return () => window.removeEventListener(PLAY_EVENT, onOtherPlay);
  }, [playerId]);

  // 卸载时主动停止播放
  useEffect(() => {
    return () => {
      const el = audioRef.current;
      if (el && !el.paused) {
        el.pause();
      }
    };
  }, []);

  const handleTogglePlay = useCallback(async () => {
    const el = audioRef.current;
    if (!el || loading || loadError) return;
    if (!el.paused) {
      el.pause();
      return;
    }

    let playUrl = resolvedUrl;
    let knownDuration = duration;
    if (!playUrl) {
      const localRef = normalizeLocalAudioRef(rawSrc);
      if (!localRef) {
        playUrl = fallbackUrl || rawSrc || "";
      } else {
        setLoading(true);
        const entry = await loadLocalAudioBlob(localRef);
        if (!mountedRef.current) return;
        if (entry) {
          playUrl = entry.url;
          setResolvedUrl(entry.url);
          if (entry.durationSec && entry.durationSec > 0) {
            knownDuration = entry.durationSec;
            setDuration(entry.durationSec);
          }
          setLoading(false);
        } else if (fallbackUrl) {
          playUrl = fallbackUrl;
          setResolvedUrl(fallbackUrl);
          setLoading(false);
        } else {
          setLoadError(true);
          setLoading(false);
          return;
        }
      }
    }
    if (!playUrl) return;
    if (el.src !== playUrl) {
      el.src = playUrl;
    }

    window.dispatchEvent(new CustomEvent(PLAY_EVENT, { detail: playerId }));
    try {
      // 若已播到末尾，重新从头起播
      if (knownDuration > 0 && el.currentTime >= knownDuration - 0.08) {
        el.currentTime = 0;
        setCurrentTime(0);
      }
      await el.play();
    } catch {
      setLoadError(true);
    }
  }, [duration, fallbackUrl, loadError, loading, playerId, rawSrc, resolvedUrl]);

  const seekByClientX = useCallback(
    (clientX: number) => {
      const track = trackRef.current;
      const el = audioRef.current;
      if (!track || !el) return;
      const total = Number.isFinite(el.duration) && el.duration > 0 ? el.duration : duration;
      if (!total || total <= 0) return;
      const rect = track.getBoundingClientRect();
      if (rect.width <= 0) return;
      const ratio = Math.max(0, Math.min(1, (clientX - rect.left) / rect.width));
      const nextTime = ratio * total;
      try {
        el.currentTime = nextTime;
      } catch {
        // 忽略个别 WebView 尚未可 seek 时的异常
      }
      setCurrentTime(nextTime);
    },
    [duration],
  );

  const progress = duration > 0 ? Math.max(0, Math.min(1, currentTime / duration)) : 0;

  return (
    <div
      className="suji-audio-player my-2.5 w-full max-w-[400px] rounded-2xl border border-paper-deep/55 bg-cloud/85 backdrop-blur-md px-3 py-2.5 shadow-[0_4px_16px_rgba(32,54,40,0.06)] flex items-center gap-3 select-none"
      onClick={(e) => e.stopPropagation()}
    >
      <audio
        ref={audioRef}
        src={resolvedUrl || undefined}
        preload="metadata"
        playsInline
        onLoadedMetadata={(e) => {
          const d = e.currentTarget.duration;
          if (Number.isFinite(d) && d > 0) setDuration(d);
        }}
        onDurationChange={(e) => {
          const d = e.currentTarget.duration;
          if (Number.isFinite(d) && d > 0) setDuration(d);
        }}
        onTimeUpdate={(e) => {
          if (scrubbingRef.current) return;
          const t = e.currentTarget.currentTime;
          setCurrentTime(t);
          if (t > duration && Number.isFinite(t)) {
            setDuration(t);
          }
        }}
        onPlay={() => setIsPlaying(true)}
        onPause={() => setIsPlaying(false)}
        onEnded={() => {
          setIsPlaying(false);
          const el = audioRef.current;
          if (el) {
            if (Number.isFinite(el.duration) && el.duration > 0) {
              setDuration(el.duration);
            }
            el.currentTime = 0;
          }
          setCurrentTime(0);
        }}
        onError={() => {
          if (resolvedUrl) setLoadError(true);
        }}
      />

      {/* 竹青圆形播放 / 暂停按钮 */}
      <button
        type="button"
        onClick={() => void handleTogglePlay()}
        disabled={loading || loadError || (!resolvedUrl && !normalizeLocalAudioRef(rawSrc))}
        aria-label={isPlaying ? "暂停语音" : "播放语音"}
        className={`w-9 h-9 rounded-full shrink-0 flex items-center justify-center transition-all duration-150 cursor-pointer active:scale-92 ${
          loadError
            ? "bg-paper-deep/55 text-ink-ghost cursor-not-allowed"
            : "bg-bamboo text-cloud shadow-[0_3px_10px_rgba(45,90,61,0.24)] hover:bg-bamboo-light"
        }`}
      >
        {loading ? (
          <span className="w-3.5 h-3.5 rounded-full border-2 border-cloud/35 border-t-cloud animate-spin" />
        ) : isPlaying ? (
          <svg width="13" height="13" viewBox="0 0 14 14" fill="currentColor">
            <rect x="2.5" y="2" width="3.2" height="10" rx="1.2" />
            <rect x="8.3" y="2" width="3.2" height="10" rx="1.2" />
          </svg>
        ) : (
          <svg
            width="13"
            height="13"
            viewBox="0 0 14 14"
            fill="currentColor"
            className="translate-x-[1px]"
          >
            <path d="M3 2.1c0-.76.82-1.23 1.48-.85l7.4 4.28a.98.98 0 0 1 0 1.7l-7.4 4.28A.98.98 0 0 1 3 10.66V2.1Z" />
          </svg>
        )}
      </button>

      {/* 右侧标题 + 柔顺可拖拽进度条 + 时长 */}
      <div className="flex-1 min-w-0 flex flex-col gap-1.5">
        <div className="flex items-center justify-between gap-2 text-[11px]">
          <span className="inline-flex items-center gap-1.5 text-ink-soft font-medium truncate">
            <span className="inline-flex items-end gap-[2px] h-3" aria-hidden="true">
              {[0.45, 0.9, 0.6, 1.0, 0.5].map((h, idx) => (
                <span
                  key={idx}
                  className={`w-[2px] rounded-full bg-bamboo/75 transition-all duration-200 ${
                    isPlaying ? "suji-wave-bar-active" : ""
                  }`}
                  style={{
                    height: `${Math.round(h * 11)}px`,
                    animationDelay: `${idx * 110}ms`,
                  }}
                />
              ))}
            </span>
            <span>{loadError ? "语音文件不可用" : loading ? "正在准备语音…" : "语音笔记"}</span>
          </span>
          <span className="font-mono text-[10.5px] tabular-nums text-ink-faint shrink-0">
            {formatTime(currentTime)}
            {duration > 0 ? ` / ${formatTime(duration)}` : ""}
          </span>
        </div>

        {/* 触摸友好的进度条 */}
        <div
          ref={trackRef}
          role="slider"
          aria-label="语音播放进度"
          aria-valuemin={0}
          aria-valuemax={Math.round(duration)}
          aria-valuenow={Math.round(currentTime)}
          tabIndex={0}
          onPointerDown={(e) => {
            if (loading || loadError || duration <= 0) return;
            scrubbingRef.current = true;
            e.currentTarget.setPointerCapture(e.pointerId);
            seekByClientX(e.clientX);
          }}
          onPointerMove={(e) => {
            if (!scrubbingRef.current) return;
            seekByClientX(e.clientX);
          }}
          onPointerUp={(e) => {
            if (!scrubbingRef.current) return;
            scrubbingRef.current = false;
            try {
              e.currentTarget.releasePointerCapture(e.pointerId);
            } catch {
              // ignore
            }
          }}
          onPointerCancel={() => {
            scrubbingRef.current = false;
          }}
          className="relative h-4 flex items-center cursor-pointer touch-none group"
        >
          <div className="w-full h-[5px] rounded-full bg-paper-deep/55 overflow-hidden">
            <div
              className="h-full rounded-full bg-bamboo transition-[width] duration-75"
              style={{ width: `${(progress * 100).toFixed(2)}%` }}
            />
          </div>
          {duration > 0 && (
            <span
              className="absolute w-3 h-3 rounded-full bg-cloud border-2 border-bamboo shadow-xs -translate-x-1/2 transition-transform duration-100 group-hover:scale-110"
              style={{ left: `${(progress * 100).toFixed(2)}%` }}
            />
          )}
        </div>
      </div>
    </div>
  );
});
