import { useEffect, useRef, useState } from "react";
import { createPortal } from "react-dom";
import {
  copyPosterToClipboard,
  DEFAULT_POSTER_OPTIONS,
  loadPosterOptions,
  renderNotePoster,
  savePosterOptions,
  savePosterPng,
  savePosterToGalleryPng,
  sharePosterPng,
  type PosterNoteInput,
  type PosterOptions,
  type PosterWatermarkDensity,
} from "../features/poster/posterRenderer";
import { getPaperThemeMeta, PAPER_THEMES, normalizePaperTheme } from "../features/settings/theme";
import type { PaperThemeId } from "../features/settings/types";
import { getErrorMessage } from "../features/notes/api";
import { showToast } from "./Toast";

interface PosterExportModalProps {
  note: PosterNoteInput | null;
  initialPaperTheme?: PaperThemeId;
  isMobile: boolean;
  onClose: () => void;
}

const WATERMARK_DENSITY_OPTIONS: Array<{ value: PosterWatermarkDensity; label: string }> = [
  { value: "light", label: "浅印" },
  { value: "medium", label: "适中" },
  { value: "strong", label: "清晰" },
];

/**
 * 锤子风格「花笺长图」实时预览与高清导出弹窗：
 * - 现场切换 5 套东方纸色 + 真实宣纸肌理实时重绘高分长图（1500px 宽 Retina 清晰度）；
 * - 支持自定义底部落款、朱砂/主题小印章、整页斜向平铺防盗水印与元信息开关（本地记忆偏好）；
 * - 桌面端一键「复制图片」直贴微信/QQ 或「保存 PNG」；移动端一键调起系统分享/存相册。
 */
export function PosterExportModal({
  note,
  initialPaperTheme,
  isMobile,
  onClose,
}: PosterExportModalProps) {
  const [paperTheme, setPaperTheme] = useState<PaperThemeId>(() =>
    normalizePaperTheme(initialPaperTheme),
  );
  const [options, setOptions] = useState<PosterOptions>(() => loadPosterOptions());
  const [customizeOpen, setCustomizeOpen] = useState(false);
  const [posterUrl, setPosterUrl] = useState<string | null>(null);
  const [posterSize, setPosterSize] = useState<{ width: number; height: number } | null>(null);
  const [rendering, setRendering] = useState(false);
  const [saving, setSaving] = useState(false);
  const [sharing, setSharing] = useState(false);
  const [copying, setCopying] = useState(false);
  const [monetRevision, setMonetRevision] = useState(0);
  const themePillRefs = useRef<Partial<Record<PaperThemeId, HTMLButtonElement | null>>>({});

  useEffect(() => {
    setPaperTheme(normalizePaperTheme(initialPaperTheme));
  }, [initialPaperTheme, note]);

  // 弹窗打开或纸色切换时，自动把当前选中的纸色胶囊（尤其是排在右侧的「莫奈」）滚动进视野中心
  useEffect(() => {
    if (!note) return;
    const raf = requestAnimationFrame(() => {
      const btn = themePillRefs.current[paperTheme];
      btn?.scrollIntoView({ behavior: "smooth", inline: "center", block: "nearest" });
    });
    return () => cancelAnimationFrame(raf);
  }, [note, paperTheme]);

  useEffect(() => {
    const onMonetChanged = () => setMonetRevision((v) => v + 1);
    window.addEventListener("suji-monet-changed", onMonetChanged);
    return () => window.removeEventListener("suji-monet-changed", onMonetChanged);
  }, []);

  const updateOption = <Key extends keyof PosterOptions>(key: Key, value: PosterOptions[Key]) => {
    setOptions((prev) => {
      const next = { ...prev, [key]: value };
      savePosterOptions(next);
      return next;
    });
  };

  useEffect(() => {
    if (!note) {
      setPosterUrl(null);
      return;
    }
    let cancelled = false;
    setRendering(true);
    // 输入水印/落款文字时短暂防抖，避免每次击键都全量重绘 2x 高清长图
    const timer = window.setTimeout(() => {
      void renderNotePoster(note, paperTheme, options)
        .then((res) => {
          if (cancelled) return;
          setPosterUrl(res.dataUrl);
          setPosterSize({ width: res.width, height: res.height });
        })
        .catch((err) => {
          if (!cancelled) showToast(`生成长图失败：${getErrorMessage(err)}`, "error");
        })
        .finally(() => {
          if (!cancelled) setRendering(false);
        });
    }, 120);
    return () => {
      cancelled = true;
      window.clearTimeout(timer);
    };
  }, [note, paperTheme, options, monetRevision]);

  useEffect(() => {
    if (!note) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [note, onClose]);

  if (!note) return null;

  const hasCustomWatermarkActive =
    options.watermarkEnabled && Boolean(options.watermarkText.trim());

  const handleSave = async () => {
    if (!posterUrl || saving) return;
    setSaving(true);
    try {
      if (isMobile) {
        const res = await savePosterToGalleryPng(posterUrl);
        showToast(
          res.savedToGallery ? "已保存到系统相册（Pictures/素记）" : "已生成长图，请选择保存方式",
          "info",
        );
      } else {
        const path = await savePosterPng(posterUrl, note.title, false);
        if (path) {
          showToast("高清长图已保存", "info");
        }
      }
    } catch (err) {
      showToast(`保存失败：${getErrorMessage(err)}`, "error");
    } finally {
      setSaving(false);
    }
  };

  const handleShareMobile = async () => {
    if (!posterUrl || sharing) return;
    setSharing(true);
    try {
      await sharePosterPng(posterUrl);
    } catch (err) {
      showToast(`分享失败：${getErrorMessage(err)}`, "error");
    } finally {
      setSharing(false);
    }
  };

  const handleCopy = async () => {
    if (!posterUrl || copying) return;
    setCopying(true);
    try {
      await copyPosterToClipboard(posterUrl);
      showToast("已复制到剪贴板，可直接 Ctrl+V 粘贴分享", "info");
    } catch (err) {
      showToast(getErrorMessage(err), "error");
    } finally {
      setCopying(false);
    }
  };

  return createPortal(
    <div
      className="fixed inset-0 z-[9997] flex items-center justify-center bg-black/55 backdrop-blur-xs p-3 sm:p-6 animate-fade-in"
      style={
        isMobile
          ? {
              paddingTop: "calc(var(--floral-safe-top, 28px) + 12px)",
              paddingBottom: "calc(var(--floral-safe-bottom, 12px) + 12px)",
            }
          : undefined
      }
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <div
        role="dialog"
        aria-modal="true"
        aria-label="素记长图海报"
        className="animate-menu-enter w-full max-w-[560px] max-h-full rounded-2xl bg-paper border border-paper-deep/70 shadow-[0_24px_64px_rgba(0,0,0,0.35)] overflow-hidden flex flex-col"
      >
        <div className="flex items-center justify-between px-4 h-12 border-b border-paper-deep/40 shrink-0">
          <div className="flex items-center gap-2 min-w-0">
            <span className="text-[14px] font-serif font-bold text-ink">素记长图</span>
            {posterSize && (
              <span className="text-[10px] font-mono text-ink-ghost tabular-nums">
                {posterSize.width} × {posterSize.height}
              </span>
            )}
          </div>
          <div className="flex items-center gap-1.5">
            <button
              type="button"
              onClick={() => setCustomizeOpen((prev) => !prev)}
              className={`inline-flex items-center gap-1.5 h-7 px-2.5 rounded-lg text-[11px] font-body border transition-all cursor-pointer ${
                customizeOpen || hasCustomWatermarkActive
                  ? "border-bamboo/55 bg-bamboo-mist text-bamboo font-medium"
                  : "border-paper-deep/55 bg-paper-warm/50 text-ink-soft hover:border-bamboo/40"
              }`}
            >
              <svg
                width="12"
                height="12"
                viewBox="0 0 16 16"
                fill="none"
                stroke="currentColor"
                strokeWidth="1.4"
                strokeLinecap="round"
                strokeLinejoin="round"
              >
                <path d="M2.5 4h11M2.5 8h11M2.5 12h11" />
                <circle cx="5.5" cy="4" r="1.4" fill="currentColor" />
                <circle cx="10.5" cy="8" r="1.4" fill="currentColor" />
                <circle cx="7" cy="12" r="1.4" fill="currentColor" />
              </svg>
              <span>水印与样式</span>
            </button>
            <button
              type="button"
              onClick={onClose}
              className="w-7 h-7 rounded-lg flex items-center justify-center text-ink-ghost hover:text-ink hover:bg-paper-warm cursor-pointer"
              aria-label="关闭"
            >
              <svg
                width="12"
                height="12"
                viewBox="0 0 12 12"
                stroke="currentColor"
                strokeWidth="1.6"
                strokeLinecap="round"
              >
                <path d="M2 2l8 8M10 2l-8 8" />
              </svg>
            </button>
          </div>
        </div>

        {/* 5 套东方纸色切换条 */}
        <div className="flex items-center justify-between gap-2 px-4 py-2 border-b border-paper-deep/30 bg-paper-warm/45 shrink-0 overflow-x-auto scrollbar-hidden">
          <span className="text-[11px] font-body text-ink-faint shrink-0">海报纸色</span>
          <div className="flex items-center gap-1.5">
            {PAPER_THEMES.map((item) => {
              const selected = item.id === paperTheme;
              const liveMeta = getPaperThemeMeta(item.id);
              return (
                <button
                  key={item.id}
                  ref={(el) => {
                    themePillRefs.current[item.id] = el;
                  }}
                  type="button"
                  onClick={() => setPaperTheme(item.id)}
                  className={`inline-flex items-center gap-1.5 px-2.5 py-1 rounded-full text-[11px] font-body border transition-all cursor-pointer shrink-0 ${
                    selected
                      ? "border-bamboo bg-bamboo-mist text-bamboo font-medium"
                      : "border-paper-deep/55 bg-paper text-ink-soft hover:border-bamboo/40"
                  }`}
                >
                  <span
                    className="w-3 h-3 rounded-full border shrink-0"
                    style={{ backgroundColor: liveMeta.paper, borderColor: liveMeta.accent }}
                  />
                  <span>{item.name}</span>
                </button>
              );
            })}
          </div>
        </div>

        {/* 可折叠：自定义水印、印章落款与显示要素 */}
        {customizeOpen && (
          <div className="px-4 py-3 border-b border-paper-deep/35 bg-paper-warm/35 shrink-0 space-y-2.5 max-h-[46vh] overflow-y-auto">
            {/* 底部落款 + 右下角印章 */}
            <div className="grid grid-cols-1 sm:grid-cols-12 gap-2">
              <div className="sm:col-span-7 space-y-1">
                <label className="block text-[10.5px] font-body text-ink-faint">
                  底部落款（留空隐藏）
                </label>
                <input
                  type="text"
                  value={options.footerText}
                  maxLength={48}
                  placeholder="例如：@你的署名 · 写于素记"
                  onChange={(e) => updateOption("footerText", e.target.value)}
                  className="w-full h-8 px-2.5 rounded-lg bg-paper border border-paper-deep/50 text-[11.5px] text-ink outline-none focus:border-bamboo"
                />
              </div>
              <div className="sm:col-span-5 space-y-1">
                <div className="flex items-center justify-between">
                  <label className="text-[10.5px] font-body text-ink-faint">
                    印章文字（1-4字）
                  </label>
                  <div className="inline-flex rounded-md border border-paper-deep/45 overflow-hidden text-[10px]">
                    <button
                      type="button"
                      onClick={() => updateOption("sealStyle", "cinnabar")}
                      className={`px-1.5 py-0.5 cursor-pointer transition-colors ${
                        options.sealStyle === "cinnabar"
                          ? "bg-[#b93b32] text-white font-medium"
                          : "bg-paper text-ink-faint hover:text-ink"
                      }`}
                    >
                      朱砂印
                    </button>
                    <button
                      type="button"
                      onClick={() => updateOption("sealStyle", "theme")}
                      className={`px-1.5 py-0.5 cursor-pointer transition-colors ${
                        options.sealStyle === "theme"
                          ? "bg-bamboo text-cloud font-medium"
                          : "bg-paper text-ink-faint hover:text-ink"
                      }`}
                    >
                      随纸色
                    </button>
                  </div>
                </div>
                <input
                  type="text"
                  value={options.sealText}
                  maxLength={4}
                  placeholder="留空隐藏"
                  onChange={(e) => updateOption("sealText", e.target.value)}
                  className="w-full h-8 px-2.5 rounded-lg bg-paper border border-paper-deep/50 text-[11.5px] font-serif text-ink outline-none focus:border-bamboo"
                />
              </div>
            </div>

            {/* 整页斜向防盗水印 */}
            <div className="rounded-xl border border-paper-deep/40 bg-paper/65 px-3 py-2 space-y-2">
              <div className="flex items-center justify-between gap-2">
                <label className="inline-flex items-center gap-2 text-[11.5px] font-body text-ink-soft cursor-pointer">
                  <input
                    type="checkbox"
                    checked={options.watermarkEnabled}
                    onChange={(e) => {
                      const nextEnabled = e.target.checked;
                      setOptions((prev) => {
                        const next: PosterOptions = {
                          ...prev,
                          watermarkEnabled: nextEnabled,
                          watermarkText:
                            nextEnabled && !prev.watermarkText.trim()
                              ? "素记 · 仅限交流分享"
                              : prev.watermarkText,
                        };
                        savePosterOptions(next);
                        return next;
                      });
                    }}
                    className="accent-bamboo cursor-pointer"
                  />
                  <span>整页斜向平铺水印</span>
                </label>
                {options.watermarkEnabled && (
                  <div className="inline-flex items-center gap-1">
                    {WATERMARK_DENSITY_OPTIONS.map((opt) => (
                      <button
                        key={opt.value}
                        type="button"
                        onClick={() => updateOption("watermarkDensity", opt.value)}
                        className={`px-2 py-0.5 rounded-md text-[10px] border cursor-pointer transition-colors ${
                          options.watermarkDensity === opt.value
                            ? "border-bamboo bg-bamboo-mist text-bamboo font-medium"
                            : "border-paper-deep/45 bg-paper text-ink-faint hover:text-ink"
                        }`}
                      >
                        {opt.label}
                      </button>
                    ))}
                  </div>
                )}
              </div>
              {options.watermarkEnabled && (
                <input
                  type="text"
                  value={options.watermarkText}
                  maxLength={36}
                  placeholder="输入斜向水印文字（例如：@张三 原创）"
                  onChange={(e) => updateOption("watermarkText", e.target.value)}
                  className="w-full h-8 px-2.5 rounded-lg bg-paper border border-paper-deep/50 text-[11.5px] text-ink outline-none focus:border-bamboo"
                />
              )}
            </div>

            {/* 纸面质感与元素开关 */}
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex flex-wrap items-center gap-1.5">
                {(
                  [
                    { key: "showPaperTexture", label: "宣纸肌理" },
                    { key: "showDate", label: "日期" },
                    { key: "showWordCount", label: "字数" },
                    { key: "showTags", label: "印签" },
                  ] as const
                ).map((item) => {
                  const active = options[item.key];
                  return (
                    <button
                      key={item.key}
                      type="button"
                      onClick={() => updateOption(item.key, !active)}
                      className={`px-2.5 py-1 rounded-full text-[10.5px] font-body border transition-all cursor-pointer ${
                        active
                          ? "border-bamboo/50 bg-bamboo-mist/80 text-bamboo font-medium"
                          : "border-paper-deep/50 bg-paper text-ink-ghost hover:text-ink-soft"
                      }`}
                    >
                      {active ? "✓ " : ""}
                      {item.label}
                    </button>
                  );
                })}
              </div>
              <button
                type="button"
                onClick={() => {
                  const reset = { ...DEFAULT_POSTER_OPTIONS };
                  setOptions(reset);
                  savePosterOptions(reset);
                }}
                className="text-[10.5px] font-body text-ink-ghost hover:text-bamboo transition-colors cursor-pointer"
              >
                恢复默认
              </button>
            </div>
          </div>
        )}

        {/* 实时长图滚动预览 */}
        <div className="flex-1 min-h-0 overflow-y-auto p-4 bg-paper-warm/60 flex justify-center">
          {rendering && !posterUrl ? (
            <div className="py-16 text-[12.5px] text-ink-ghost">正在排版生成高清长图…</div>
          ) : posterUrl ? (
            <img
              src={posterUrl}
              alt="素记长图预览"
              className={`w-full max-w-[420px] h-auto self-start rounded-xl shadow-md transition-opacity duration-200 ${
                rendering ? "opacity-60" : "opacity-100"
              }`}
            />
          ) : null}
        </div>

        {/* 底部保存/分享/复制操作栏 */}
        <div className="flex items-center justify-end gap-2 px-4 py-3 border-t border-paper-deep/40 bg-paper shrink-0">
          {isMobile ? (
            <>
              <button
                type="button"
                disabled={!posterUrl || sharing || saving}
                onClick={() => void handleShareMobile()}
                className="h-9 px-4 rounded-xl border border-paper-deep/65 text-[12.5px] font-body text-ink-soft hover:text-bamboo hover:border-bamboo/45 transition-colors cursor-pointer disabled:opacity-45"
              >
                {sharing ? "调起中…" : "分享"}
              </button>
              <button
                type="button"
                disabled={!posterUrl || saving || sharing}
                onClick={() => void handleSave()}
                className="h-9 px-5 rounded-xl bg-bamboo text-cloud text-[12.5px] font-medium hover:bg-bamboo-light transition-colors cursor-pointer disabled:opacity-45"
              >
                {saving ? "保存中…" : "保存到相册"}
              </button>
            </>
          ) : (
            <>
              <button
                type="button"
                disabled={!posterUrl || copying}
                onClick={() => void handleCopy()}
                className="h-9 px-4 rounded-xl border border-paper-deep/65 text-[12.5px] font-body text-ink-soft hover:text-bamboo hover:border-bamboo/45 transition-colors cursor-pointer disabled:opacity-45"
              >
                {copying ? "复制中…" : "复制图片"}
              </button>
              <button
                type="button"
                disabled={!posterUrl || saving}
                onClick={() => void handleSave()}
                className="h-9 px-5 rounded-xl bg-bamboo text-cloud text-[12.5px] font-medium hover:bg-bamboo-light transition-colors cursor-pointer disabled:opacity-45"
              >
                {saving ? "导出中…" : "保存高清 PNG"}
              </button>
            </>
          )}
        </div>
      </div>
    </div>,
    document.body,
  );
}
