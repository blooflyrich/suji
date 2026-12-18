import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { convertFileSrc } from "@tauri-apps/api/core";
import { useTranslation } from "react-i18next";
import { showToast } from "../../components/Toast";
import { copyImageToClipboard } from "../images/copyImage";
import { resolveMarkdownImageSrc } from "../markdown/imageSrc";
import { getErrorMessage, ocrGetForImage, ocrRunForImage } from "../notes/api";
import type { OcrSidecarV1 } from "../notes/types";
import { computeAnchoredLightboxZoom } from "./annotationDoc";
import "./ImageLightbox.css";

interface ImageLightboxProps {
  images: string[];
  initialIndex: number;
  imageBaseDir?: string;
  isMobile?: boolean;
  onClose: () => void;
  onEdit?: (rawSrc: string) => void;
}

const MIN_SCALE = 1;
const MAX_SCALE = 5;

function clamp(value: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, value));
}

function isLocalMediaRef(raw: string): boolean {
  const trimmed = raw.trim().toLowerCase();
  return (
    Boolean(trimmed) &&
    !trimmed.startsWith("http://") &&
    !trimmed.startsWith("https://") &&
    !trimmed.startsWith("data:") &&
    !trimmed.startsWith("blob:")
  );
}

function isOcrLangPackMissingError(err: unknown): boolean {
  if (typeof err === "object" && err !== null && "code" in err) {
    return (err as { code?: unknown }).code === "ocrLanguagePackMissing";
  }
  return String(err).includes("ocrLanguagePackMissing");
}

function touchDistance(t1: Touch, t2: Touch): number {
  return Math.hypot(t1.clientX - t2.clientX, t1.clientY - t2.clientY);
}

/**
 * v1.6.0 图片沉浸灯箱：
 * - 点击笔记图片先进入高清缩放灯箱（双指捏合 / 滚轮缩放 / 双击 2.5× / 拖拽平移 / 多图左右切换 / 下滑关闭）；
 * - 底部醒目「编辑标注」胶囊一键无缝切入图片编辑器，看细节不误触、想标注一步直达。
 */
export function ImageLightbox({
  images,
  initialIndex,
  imageBaseDir,
  isMobile = false,
  onClose,
  onEdit,
}: ImageLightboxProps) {
  const { t } = useTranslation();
  const safeImages = useMemo(() => (images.length > 0 ? images : []), [images]);
  const [index, setIndex] = useState(() =>
    clamp(initialIndex, 0, Math.max(0, safeImages.length - 1)),
  );
  const [scale, setScale] = useState(1);
  const [offset, setOffset] = useState({ x: 0, y: 0 });
  const [animateTransform, setAnimateTransform] = useState(false);
  const [dismissOffsetY, setDismissOffsetY] = useState(0);
  const [copying, setCopying] = useState(false);
  const [copied, setCopied] = useState(false);
  const copiedTimerRef = useRef<number | null>(null);
  const [ocrOpen, setOcrOpen] = useState(false);
  const [ocrLoading, setOcrLoading] = useState(false);
  const [ocrSidecar, setOcrSidecar] = useState<OcrSidecarV1 | null>(null);
  const [ocrError, setOcrError] = useState<string | null>(null);
  const [ocrLangMissing, setOcrLangMissing] = useState(false);
  const [ocrCopied, setOcrCopied] = useState(false);
  const ocrCopiedTimerRef = useRef<number | null>(null);
  const ocrSeqRef = useRef(0);

  const stageRef = useRef<HTMLDivElement>(null);
  const backdropRef = useRef<HTMLDivElement>(null);
  const imgRef = useRef<HTMLImageElement>(null);
  const scaleRef = useRef(scale);
  scaleRef.current = scale;
  const offsetRef = useRef(offset);
  offsetRef.current = offset;
  const indexRef = useRef(index);
  indexRef.current = index;
  const lastTapRef = useRef(0);
  const dragMovedRef = useRef(false);
  const dragRef = useRef<{
    active: boolean;
    startX: number;
    startY: number;
    origX: number;
    origY: number;
  }>({ active: false, startX: 0, startY: 0, origX: 0, origY: 0 });

  const isPointInsideImage = useCallback((clientX: number, clientY: number) => {
    const rect = imgRef.current?.getBoundingClientRect();
    if (!rect || rect.width <= 0 || rect.height <= 0) return false;
    return (
      clientX >= rect.left && clientX <= rect.right && clientY >= rect.top && clientY <= rect.bottom
    );
  }, []);

  const currentRawSrc = safeImages[index] ?? "";
  const resolvedSrc = useMemo(
    () => resolveMarkdownImageSrc(currentRawSrc, imageBaseDir, convertFileSrc),
    [currentRawSrc, imageBaseDir],
  );

  const handleCopyCurrentImage = useCallback(async () => {
    if (copying || !currentRawSrc) return;
    setCopying(true);
    try {
      await copyImageToClipboard({
        rawSrc: currentRawSrc,
        resolvedSrc,
        imgEl: imgRef.current,
      });
      setCopied(true);
      showToast(t("imageEditor.copied", { defaultValue: "已复制图片" }), "info");
      if (copiedTimerRef.current !== null) window.clearTimeout(copiedTimerRef.current);
      copiedTimerRef.current = window.setTimeout(() => {
        setCopied(false);
        copiedTimerRef.current = null;
      }, 1400);
    } catch (err) {
      showToast(
        `${t("imageEditor.copyFailed", { defaultValue: "复制图片失败" })}：${getErrorMessage(err)}`,
        "error",
      );
    } finally {
      setCopying(false);
    }
  }, [copying, currentRawSrc, resolvedSrc, t]);

  useEffect(() => {
    setCopied(false);
    setOcrOpen(false);
    setOcrLoading(false);
    setOcrSidecar(null);
    setOcrError(null);
    setOcrLangMissing(false);
    setOcrCopied(false);
    const seq = ++ocrSeqRef.current;
    if (!isMobile && isLocalMediaRef(currentRawSrc)) {
      void ocrGetForImage(currentRawSrc)
        .then((res) => {
          if (ocrSeqRef.current === seq) {
            setOcrSidecar(res);
          }
        })
        .catch(() => {
          // 静默忽略缓存读取失败，用户主动点击「识字」时再给出提示
        });
    }
    return () => {
      if (copiedTimerRef.current !== null) {
        window.clearTimeout(copiedTimerRef.current);
        copiedTimerRef.current = null;
      }
      if (ocrCopiedTimerRef.current !== null) {
        window.clearTimeout(ocrCopiedTimerRef.current);
        ocrCopiedTimerRef.current = null;
      }
    };
  }, [currentRawSrc, isMobile]);

  const handleRunOcr = useCallback(
    async (force: boolean) => {
      if (!isLocalMediaRef(currentRawSrc)) {
        showToast(
          t("lightbox.ocrLocalOnly", { defaultValue: "暂仅支持对本地图片离线识字" }),
          "info",
        );
        return;
      }
      const seq = ++ocrSeqRef.current;
      setOcrLoading(true);
      setOcrError(null);
      setOcrLangMissing(false);
      try {
        const res = await ocrRunForImage(currentRawSrc, force);
        if (ocrSeqRef.current === seq) {
          setOcrSidecar(res);
        }
      } catch (err) {
        if (ocrSeqRef.current === seq) {
          if (isOcrLangPackMissingError(err)) {
            setOcrLangMissing(true);
            setOcrError(
              t("lightbox.ocrLangPackMissing", {
                defaultValue:
                  "系统未安装简体中文 OCR 语言包，请在 Windows「设置 → 时间和语言 → 语言和区域」中添加简体中文语言功能后重试。",
              }),
            );
          } else {
            setOcrError(
              t("lightbox.ocrFailed", {
                error: getErrorMessage(err),
                defaultValue: `识字失败：${getErrorMessage(err)}`,
              }),
            );
          }
        }
      } finally {
        if (ocrSeqRef.current === seq) {
          setOcrLoading(false);
        }
      }
    },
    [currentRawSrc, t],
  );

  const handleToggleOcrPanel = useCallback(() => {
    if (!isLocalMediaRef(currentRawSrc)) {
      showToast(t("lightbox.ocrLocalOnly", { defaultValue: "暂仅支持对本地图片离线识字" }), "info");
      return;
    }
    setOcrOpen((prev) => {
      const next = !prev;
      if (next && !ocrSidecar && !ocrLoading) {
        void handleRunOcr(false);
      }
      return next;
    });
  }, [currentRawSrc, handleRunOcr, ocrLoading, ocrSidecar, t]);

  const handleCopyOcrText = useCallback(async () => {
    const text = ocrSidecar?.text?.trim();
    if (!text) return;
    try {
      await navigator.clipboard.writeText(text);
      setOcrCopied(true);
      showToast(t("lightbox.ocrCopied", { defaultValue: "已复制图中文字" }), "info");
      if (ocrCopiedTimerRef.current !== null) window.clearTimeout(ocrCopiedTimerRef.current);
      ocrCopiedTimerRef.current = window.setTimeout(() => {
        setOcrCopied(false);
        ocrCopiedTimerRef.current = null;
      }, 1400);
    } catch (err) {
      showToast(getErrorMessage(err), "error");
    }
  }, [ocrSidecar, t]);

  const resetZoom = useCallback((animated = true) => {
    setAnimateTransform(animated);
    setScale(1);
    setOffset({ x: 0, y: 0 });
    setDismissOffsetY(0);
  }, []);

  const goTo = useCallback(
    (nextIndex: number) => {
      if (safeImages.length <= 1) return;
      const clamped = clamp(nextIndex, 0, safeImages.length - 1);
      if (clamped === indexRef.current) return;
      setIndex(clamped);
      resetZoom(false);
    },
    [safeImages.length, resetZoom],
  );

  const toggleDoubleZoom = useCallback(() => {
    setAnimateTransform(true);
    if (scaleRef.current > 1.08) {
      setScale(1);
      setOffset({ x: 0, y: 0 });
    } else {
      setScale(2.5);
      setOffset({ x: 0, y: 0 });
    }
  }, []);

  const stepZoom = useCallback((delta: number) => {
    setAnimateTransform(true);
    setScale((prev) => {
      const next = clamp(Math.round((prev + delta) * 100) / 100, MIN_SCALE, MAX_SCALE);
      if (next <= 1.02) {
        setOffset({ x: 0, y: 0 });
        return 1;
      }
      return next;
    });
  }, []);

  // 键盘导航（PC 端）：Esc 关闭、左右切换、+/- 缩放、0 还原
  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        event.preventDefault();
        onClose();
      } else if (event.key === "ArrowLeft") {
        event.preventDefault();
        goTo(indexRef.current - 1);
      } else if (event.key === "ArrowRight") {
        event.preventDefault();
        goTo(indexRef.current + 1);
      } else if (event.key === "+" || event.key === "=") {
        event.preventDefault();
        stepZoom(0.4);
      } else if (event.key === "-") {
        event.preventDefault();
        stepZoom(-0.4);
      } else if (event.key === "0") {
        event.preventDefault();
        resetZoom(true);
      } else if (
        !isMobile &&
        (event.ctrlKey || event.metaKey) &&
        !event.altKey &&
        event.key.toLowerCase() === "c"
      ) {
        if (window.getSelection()?.toString()) {
          return;
        }
        event.preventDefault();
        void handleCopyCurrentImage();
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [onClose, goTo, stepZoom, resetZoom, isMobile, handleCopyCurrentImage]);

  // 原生非被动 wheel 监听：彻底阻止 WebView2 Ctrl+滚轮整页缩放并围绕光标锚点缩放
  useEffect(() => {
    const backdrop = backdropRef.current;
    if (!backdrop) return;
    const onWheel = (e: WheelEvent) => {
      if ((e.target as HTMLElement | null)?.closest(".floral-lightbox-ocr-panel")) {
        return;
      }
      e.preventDefault();
      e.stopPropagation();
      const stage = stageRef.current;
      const rect = stage?.getBoundingClientRect() ?? backdrop.getBoundingClientRect();
      const centerX = rect.left + rect.width / 2;
      const centerY = rect.top + rect.height / 2;
      const next = computeAnchoredLightboxZoom({
        currentScale: scaleRef.current,
        currentOffset: offsetRef.current,
        deltaY: e.deltaY,
        pointerRelCenterX: e.clientX - centerX,
        pointerRelCenterY: e.clientY - centerY,
        viewportWidth: rect.width,
        viewportHeight: rect.height,
        minScale: MIN_SCALE,
        maxScale: MAX_SCALE,
      });
      setAnimateTransform(false);
      setScale(next.scale);
      setOffset(next.offset);
    };
    backdrop.addEventListener("wheel", onWheel, { passive: false });
    return () => backdrop.removeEventListener("wheel", onWheel);
  }, [currentRawSrc]);

  // 原生非被动触摸手势：双指缩放 / 放大后单指平移 / 1× 下左右切图 / 1× 下滑关闭 / 双击缩放
  useEffect(() => {
    const stage = stageRef.current;
    if (!stage) return;

    let mode: "none" | "pinch" | "pan" | "swipeX" | "dismissY" = "none";
    let startX = 0;
    let startY = 0;
    let lastX = 0;
    let lastY = 0;
    let origX = 0;
    let origY = 0;
    let pinchStartDist = 0;
    let pinchStartScale = 1;
    let moved = false;

    const onTouchStart = (e: TouchEvent) => {
      moved = false;
      setAnimateTransform(false);
      if (e.touches.length === 2) {
        mode = "pinch";
        pinchStartDist = Math.max(10, touchDistance(e.touches[0], e.touches[1]));
        pinchStartScale = scaleRef.current;
        return;
      }
      if (e.touches.length === 1) {
        const t = e.touches[0];
        startX = t.clientX;
        startY = t.clientY;
        lastX = t.clientX;
        lastY = t.clientY;
        origX = offsetRef.current.x;
        origY = offsetRef.current.y;
        mode = scaleRef.current > 1.04 ? "pan" : "none";
      }
    };

    const onTouchMove = (e: TouchEvent) => {
      if (e.touches.length === 2) {
        e.preventDefault();
        moved = true;
        const dist = touchDistance(e.touches[0], e.touches[1]);
        if (mode !== "pinch") {
          mode = "pinch";
          pinchStartDist = Math.max(10, dist);
          pinchStartScale = scaleRef.current;
          return;
        }
        const nextScale = clamp(pinchStartScale * (dist / pinchStartDist), MIN_SCALE, MAX_SCALE);
        setScale(nextScale);
        if (nextScale <= 1.02) setOffset({ x: 0, y: 0 });
        return;
      }
      if (e.touches.length !== 1) return;
      const t = e.touches[0];
      const dx = t.clientX - startX;
      const dy = t.clientY - startY;
      lastX = t.clientX;
      lastY = t.clientY;

      if (Math.hypot(dx, dy) > 8) moved = true;

      if (mode === "pan") {
        e.preventDefault();
        const maxPanX = ((scaleRef.current - 1) * window.innerWidth) / 2 + 60;
        const maxPanY = ((scaleRef.current - 1) * window.innerHeight) / 2 + 60;
        setOffset({
          x: clamp(origX + dx, -maxPanX, maxPanX),
          y: clamp(origY + dy, -maxPanY, maxPanY),
        });
        return;
      }

      if (mode === "none" && Math.hypot(dx, dy) >= 10) {
        if (Math.abs(dx) > Math.abs(dy) * 1.2 && safeImages.length > 1) {
          mode = "swipeX";
        } else if (dy > 10 && Math.abs(dy) > Math.abs(dx)) {
          mode = "dismissY";
        }
      }

      if (mode === "swipeX") {
        e.preventDefault();
        setOffset({ x: dx * 0.65, y: 0 });
      } else if (mode === "dismissY") {
        e.preventDefault();
        setDismissOffsetY(Math.max(0, dy));
      }
    };

    const onTouchEnd = (e: TouchEvent) => {
      const dx = lastX - startX;
      const dy = lastY - startY;

      if (mode === "pinch") {
        if (scaleRef.current < 1.06) resetZoom(true);
        mode = "none";
        return;
      }
      if (mode === "swipeX") {
        if (dx <= -54 && indexRef.current < safeImages.length - 1) {
          goTo(indexRef.current + 1);
        } else if (dx >= 54 && indexRef.current > 0) {
          goTo(indexRef.current - 1);
        } else {
          setAnimateTransform(true);
          setOffset({ x: 0, y: 0 });
        }
        mode = "none";
        return;
      }
      if (mode === "dismissY") {
        if (dy >= 92) {
          onClose();
        } else {
          setAnimateTransform(true);
          setDismissOffsetY(0);
        }
        mode = "none";
        return;
      }
      if (!moved) {
        // v1.9.1：移动端单点非图片区域的深色背景即刻快捷退出；点在图片本体上保留双击 2.5× 缩放
        const target = e.target as HTMLElement | null;
        if (!target?.closest("button") && !isPointInsideImage(startX, startY)) {
          e.preventDefault();
          lastTapRef.current = 0;
          mode = "none";
          onClose();
          return;
        }
        if (mode !== "pan") {
          const now = performance.now();
          if (now - lastTapRef.current < 280) {
            lastTapRef.current = 0;
            toggleDoubleZoom();
          } else {
            lastTapRef.current = now;
          }
        }
      }
      mode = "none";
    };

    stage.addEventListener("touchstart", onTouchStart, { passive: true });
    stage.addEventListener("touchmove", onTouchMove, { passive: false });
    stage.addEventListener("touchend", onTouchEnd, { passive: false });
    stage.addEventListener("touchcancel", onTouchEnd, { passive: true });
    return () => {
      stage.removeEventListener("touchstart", onTouchStart);
      stage.removeEventListener("touchmove", onTouchMove);
      stage.removeEventListener("touchend", onTouchEnd);
      stage.removeEventListener("touchcancel", onTouchEnd);
    };
  }, [safeImages.length, goTo, onClose, resetZoom, toggleDoubleZoom, isPointInsideImage]);

  if (!currentRawSrc) return null;

  const backdropAlpha = clamp(0.94 - dismissOffsetY / 420, 0.35, 0.94);

  return createPortal(
    <div
      ref={backdropRef}
      className="floral-lightbox-backdrop"
      style={{ background: `rgba(15, 16, 15, ${backdropAlpha})` }}
      role="dialog"
      aria-modal="true"
      aria-label="查看图片"
      onClick={(e) => {
        if (dragMovedRef.current) {
          dragMovedRef.current = false;
          return;
        }
        const target = e.target as HTMLElement | null;
        if (
          target?.closest(
            "button, .floral-lightbox-bar, .floral-lightbox-pill, .floral-lightbox-ocr-panel",
          )
        ) {
          return;
        }
        if (!isPointInsideImage(e.clientX, e.clientY)) {
          onClose();
        }
      }}
    >
      <div className="floral-lightbox-topbar">
        <div className="flex items-center gap-2">
          {safeImages.length > 1 && (
            <span className="floral-lightbox-pill">
              {index + 1} / {safeImages.length}
            </span>
          )}
          {scale > 1.05 && <span className="floral-lightbox-pill">{Math.round(scale * 100)}%</span>}
        </div>
        <button
          type="button"
          className="floral-lightbox-icon-btn"
          onClick={onClose}
          title="关闭（Esc）"
          aria-label="关闭"
        >
          <svg
            width="18"
            height="18"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            strokeWidth="2.2"
            strokeLinecap="round"
          >
            <path d="M18 6L6 18M6 6l12 12" />
          </svg>
        </button>
      </div>

      <div
        ref={stageRef}
        className="floral-lightbox-stage"
        style={{ cursor: scale > 1.04 ? "grab" : "zoom-in" }}
        onDoubleClick={(e) => {
          if (!isMobile && isPointInsideImage(e.clientX, e.clientY)) toggleDoubleZoom();
        }}
        onMouseDown={(e) => {
          dragMovedRef.current = false;
          if (scale <= 1.04 || e.button !== 0) return;
          e.preventDefault();
          setAnimateTransform(false);
          dragRef.current = {
            active: true,
            startX: e.clientX,
            startY: e.clientY,
            origX: offset.x,
            origY: offset.y,
          };
        }}
        onMouseMove={(e) => {
          if (!dragRef.current.active) return;
          const dx = e.clientX - dragRef.current.startX;
          const dy = e.clientY - dragRef.current.startY;
          if (Math.hypot(dx, dy) > 5) dragMovedRef.current = true;
          setOffset({ x: dragRef.current.origX + dx, y: dragRef.current.origY + dy });
        }}
        onMouseUp={() => {
          dragRef.current.active = false;
        }}
        onMouseLeave={() => {
          dragRef.current.active = false;
        }}
      >
        {!isMobile && safeImages.length > 1 && index > 0 && (
          <button
            type="button"
            className="floral-lightbox-nav prev"
            onClick={(e) => {
              e.stopPropagation();
              goTo(index - 1);
            }}
            aria-label="上一张"
          >
            <svg
              width="20"
              height="20"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              strokeWidth="2.2"
              strokeLinecap="round"
              strokeLinejoin="round"
            >
              <path d="M15 18l-6-6 6-6" />
            </svg>
          </button>
        )}

        <img
          ref={imgRef}
          src={resolvedSrc}
          data-floral-raw-src={currentRawSrc}
          alt=""
          draggable={false}
          className="floral-lightbox-img"
          style={{
            transform: `translate3d(${offset.x}px, ${offset.y + dismissOffsetY}px, 0) scale(${scale})`,
            transition: animateTransform
              ? "transform 200ms cubic-bezier(0.22, 1, 0.36, 1)"
              : "none",
          }}
        />

        {!isMobile && safeImages.length > 1 && index < safeImages.length - 1 && (
          <button
            type="button"
            className="floral-lightbox-nav next"
            onClick={(e) => {
              e.stopPropagation();
              goTo(index + 1);
            }}
            aria-label="下一张"
          >
            <svg
              width="20"
              height="20"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              strokeWidth="2.2"
              strokeLinecap="round"
              strokeLinejoin="round"
            >
              <path d="M9 18l6-6-6-6" />
            </svg>
          </button>
        )}
      </div>

      <div className="floral-lightbox-footer">
        {!isMobile && ocrOpen && (
          <div
            className="floral-lightbox-ocr-panel"
            role="region"
            aria-label={t("lightbox.ocrTitle", { defaultValue: "图中文字" })}
          >
            <div className="floral-lightbox-ocr-header">
              <span className="floral-lightbox-ocr-title">
                {t("lightbox.ocrTitle", { defaultValue: "图中文字" })}
              </span>
              <div className="floral-lightbox-ocr-actions">
                <button
                  type="button"
                  className="floral-lightbox-ocr-action"
                  disabled={ocrLoading}
                  onClick={() => void handleRunOcr(true)}
                >
                  {t("lightbox.ocrRerun", { defaultValue: "重新识别" })}
                </button>
                {ocrSidecar?.text.trim() ? (
                  <button
                    type="button"
                    className="floral-lightbox-ocr-action primary"
                    onClick={() => void handleCopyOcrText()}
                  >
                    {ocrCopied
                      ? t("imageEditor.copiedShort", { defaultValue: "已复制" })
                      : t("lightbox.ocrCopyAll", { defaultValue: "复制全部" })}
                  </button>
                ) : null}
                <button
                  type="button"
                  className="floral-lightbox-ocr-action"
                  onClick={() => setOcrOpen(false)}
                >
                  {t("lightbox.close", { defaultValue: "关闭" })}
                </button>
              </div>
            </div>
            <div className="floral-lightbox-ocr-body">
              {ocrLoading ? (
                <p className="floral-lightbox-ocr-hint">
                  {t("lightbox.ocrLoading", { defaultValue: "正在离线识别图中文字…" })}
                </p>
              ) : ocrError ? (
                <p className={`floral-lightbox-ocr-hint ${ocrLangMissing ? "warn" : "error"}`}>
                  {ocrError}
                </p>
              ) : ocrSidecar?.text.trim() ? (
                <div className="floral-lightbox-ocr-text">{ocrSidecar.text}</div>
              ) : (
                <p className="floral-lightbox-ocr-hint">
                  {t("lightbox.ocrEmpty", { defaultValue: "未在图中识别到文字" })}
                </p>
              )}
            </div>
          </div>
        )}
        {safeImages.length > 1 && safeImages.length <= 12 && (
          <div className="floral-lightbox-dots" aria-hidden="true">
            {safeImages.map((src, i) => (
              <span
                key={`${src}-${i}`}
                className={`floral-lightbox-dot ${i === index ? "active" : ""}`}
              />
            ))}
          </div>
        )}
        <div className="floral-lightbox-bar">
          {!isMobile && (
            <>
              <button
                type="button"
                className="floral-lightbox-btn"
                onClick={() => stepZoom(-0.35)}
                title="缩小"
              >
                −
              </button>
              <button
                type="button"
                className="floral-lightbox-btn"
                onClick={() => resetZoom(true)}
                title="还原比例"
              >
                {Math.round(scale * 100)}%
              </button>
              <button
                type="button"
                className="floral-lightbox-btn"
                onClick={() => stepZoom(0.35)}
                title="放大"
              >
                +
              </button>
              <span className="floral-lightbox-divider" />
              <button
                type="button"
                className="floral-lightbox-btn"
                onClick={() => void handleCopyCurrentImage()}
                disabled={copying}
                title={t("imageEditor.copyImageShortcut", { defaultValue: "复制图片（Ctrl+C）" })}
              >
                {copied ? (
                  <svg
                    width="14"
                    height="14"
                    viewBox="0 0 24 24"
                    fill="none"
                    stroke="currentColor"
                    strokeWidth="2.2"
                    strokeLinecap="round"
                    strokeLinejoin="round"
                  >
                    <polyline points="20 6 9 17 4 12" />
                  </svg>
                ) : (
                  <svg
                    width="14"
                    height="14"
                    viewBox="0 0 24 24"
                    fill="none"
                    stroke="currentColor"
                    strokeWidth="2"
                    strokeLinecap="round"
                    strokeLinejoin="round"
                  >
                    <rect x="9" y="9" width="13" height="13" rx="2" ry="2" />
                    <path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1" />
                  </svg>
                )}
                <span>
                  {copied
                    ? t("imageEditor.copiedShort", { defaultValue: "已复制" })
                    : t("imageEditor.copyImage", { defaultValue: "复制图片" })}
                </span>
              </button>
              {isLocalMediaRef(currentRawSrc) && (
                <>
                  <span className="floral-lightbox-divider" />
                  <button
                    type="button"
                    className={`floral-lightbox-btn ${ocrOpen ? "active" : ""}`}
                    onClick={handleToggleOcrPanel}
                    title={t("lightbox.ocrTitle", { defaultValue: "图中文字" })}
                  >
                    <svg
                      width="14"
                      height="14"
                      viewBox="0 0 24 24"
                      fill="none"
                      stroke="currentColor"
                      strokeWidth="2"
                      strokeLinecap="round"
                      strokeLinejoin="round"
                    >
                      <path d="M4 7V5a1 1 0 0 1 1-1h2" />
                      <path d="M17 4h2a1 1 0 0 1 1 1v2" />
                      <path d="M20 17v2a1 1 0 0 1-1 1h-2" />
                      <path d="M7 20H5a1 1 0 0 1-1-1v-2" />
                      <path d="M8 9h8" />
                      <path d="M12 9v7" />
                    </svg>
                    <span>{t("lightbox.ocr", { defaultValue: "识字" })}</span>
                    {ocrSidecar?.status === "ok" && ocrSidecar.text.trim() ? (
                      <span className="floral-lightbox-ocr-ready-dot" aria-hidden="true" />
                    ) : null}
                  </button>
                </>
              )}
              {onEdit && <span className="floral-lightbox-divider" />}
            </>
          )}
          {isMobile && scale > 1.05 && (
            <button type="button" className="floral-lightbox-btn" onClick={() => resetZoom(true)}>
              还原
            </button>
          )}
          {onEdit && (
            <button
              type="button"
              className="floral-lightbox-btn primary"
              onClick={() => {
                const target = currentRawSrc;
                onClose();
                onEdit(target);
              }}
            >
              <svg
                width="14"
                height="14"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                strokeWidth="2.1"
                strokeLinecap="round"
                strokeLinejoin="round"
              >
                <path d="M12 20h9" />
                <path d="M16.5 3.5a2.121 2.121 0 0 1 3 3L7 19l-4 1 1-4L16.5 3.5z" />
              </svg>
              <span>编辑标注</span>
            </button>
          )}
        </div>
      </div>
    </div>,
    document.body,
  );
}
