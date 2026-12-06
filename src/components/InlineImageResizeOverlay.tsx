import { useCallback, useEffect, useLayoutEffect, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { clampImageWidthPercent } from "../features/markdown/imageResize";

export interface InlineImageResizeOverlayProps {
  /** 当前选中的图片 DOM 元素 */
  imageEl: HTMLImageElement | null;
  /** 编辑器 / 预览根容器（计算百分比宽度的基准容器） */
  containerEl: HTMLElement | null;
  /** 是否允许直接在笔记内缩放图片 */
  canResize: boolean;
  /** 图片当前自定义宽度百分比（null 表示自适应默认态） */
  widthPercent: number | null;
  /** 提交新的百分比宽度（20–100，或 null 恢复自适应） */
  onCommitWidth: (widthPercent: number | null) => void;
  /** 查看大图（灯箱） */
  onPreview?: () => void;
  /** 复制图片到系统剪贴板 */
  onCopy?: () => void | Promise<void>;
  /** 进入图片标注编辑器 */
  onEdit?: () => void;
  /** 删除图片（仅普通笔记） */
  onDelete?: () => void;
  /** 取消选中 */
  onClose: () => void;
}

interface OverlayGeometry {
  top: number;
  left: number;
  right: number;
  bottom: number;
  width: number;
  height: number;
  containerWidth: number;
}

function readGeometry(
  img: HTMLImageElement,
  container: HTMLElement | null,
): OverlayGeometry | null {
  if (!img.isConnected) return null;
  const rect = img.getBoundingClientRect();
  if (rect.width <= 0 || rect.height <= 0) return null;
  if (rect.bottom < 0 || rect.top > window.innerHeight) return null;
  const containerWidth = Math.max(
    120,
    container?.clientWidth || img.parentElement?.clientWidth || window.innerWidth - 32,
  );
  return {
    top: rect.top,
    left: rect.left,
    right: rect.right,
    bottom: rect.bottom,
    width: rect.width,
    height: rect.height,
    containerWidth,
  };
}

/**
 * 笔记内选中图片后的原生等比例缩放浮层（PC 鼠标 + 移动端触控双端一致）：
 * - 右下角可拖拽等比缩放手柄（松手即持久化宽度百分比）；
 * - 顶部紧凑操作条：− / 实时百分比 / + / 自适应复位 + 查看大图 / 标注 / 删除。
 */
export function InlineImageResizeOverlay({
  imageEl,
  containerEl,
  canResize,
  widthPercent,
  onCommitWidth,
  onPreview,
  onCopy,
  onEdit,
  onDelete,
  onClose,
}: InlineImageResizeOverlayProps) {
  const [geom, setGeom] = useState<OverlayGeometry | null>(null);
  const [draggingPct, setDraggingPct] = useState<number | null>(null);
  const [copied, setCopied] = useState(false);
  const [copying, setCopying] = useState(false);
  const toolbarRef = useRef<HTMLDivElement>(null);
  const [toolbarWidth, setToolbarWidth] = useState(260);
  const draggingRef = useRef(false);
  const copiedTimerRef = useRef<number | null>(null);

  const handleCopy = useCallback(async () => {
    if (!onCopy || copying) return;
    setCopying(true);
    try {
      await onCopy();
      setCopied(true);
      if (copiedTimerRef.current !== null) window.clearTimeout(copiedTimerRef.current);
      copiedTimerRef.current = window.setTimeout(() => {
        setCopied(false);
        copiedTimerRef.current = null;
      }, 1400);
    } finally {
      setCopying(false);
    }
  }, [onCopy, copying]);

  useEffect(() => {
    setCopied(false);
    return () => {
      if (copiedTimerRef.current !== null) {
        window.clearTimeout(copiedTimerRef.current);
        copiedTimerRef.current = null;
      }
    };
  }, [imageEl]);

  const syncGeom = useCallback(() => {
    if (!imageEl || !imageEl.isConnected) {
      setGeom(null);
      return;
    }
    setGeom(readGeometry(imageEl, containerEl));
  }, [imageEl, containerEl]);

  useLayoutEffect(() => {
    syncGeom();
  }, [syncGeom, widthPercent]);

  useLayoutEffect(() => {
    if (toolbarRef.current) {
      const w = toolbarRef.current.offsetWidth;
      if (w > 0) setToolbarWidth(w);
    }
  });

  useEffect(() => {
    if (!imageEl) return;
    let rafId = 0;
    const onScrollOrResize = () => {
      if (rafId) return;
      rafId = requestAnimationFrame(() => {
        rafId = 0;
        syncGeom();
      });
    };
    window.addEventListener("scroll", onScrollOrResize, { capture: true, passive: true });
    window.addEventListener("resize", onScrollOrResize, { passive: true });

    let ro: ResizeObserver | null = null;
    if (typeof ResizeObserver !== "undefined") {
      ro = new ResizeObserver(() => {
        if (!draggingRef.current) onScrollOrResize();
      });
      ro.observe(imageEl);
      if (containerEl) ro.observe(containerEl);
    }

    const onGlobalPointerDown = (event: PointerEvent) => {
      if (draggingRef.current) return;
      const target = event.target as HTMLElement | null;
      if (!target) return;
      if (target === imageEl) return;
      if (target.closest(".floral-inline-img-overlay")) return;
      onClose();
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        onClose();
        return;
      }
      if (
        onCopy &&
        (event.ctrlKey || event.metaKey) &&
        !event.altKey &&
        event.key.toLowerCase() === "c"
      ) {
        const active = document.activeElement;
        if (active instanceof HTMLInputElement || active instanceof HTMLTextAreaElement) return;
        const selectedText = window.getSelection()?.toString() ?? "";
        if (selectedText.length > 0) return;
        event.preventDefault();
        void handleCopy();
      }
    };

    document.addEventListener("pointerdown", onGlobalPointerDown, true);
    document.addEventListener("keydown", onKeyDown);
    return () => {
      if (rafId) cancelAnimationFrame(rafId);
      window.removeEventListener("scroll", onScrollOrResize, true);
      window.removeEventListener("resize", onScrollOrResize);
      ro?.disconnect();
      document.removeEventListener("pointerdown", onGlobalPointerDown, true);
      document.removeEventListener("keydown", onKeyDown);
    };
  }, [imageEl, containerEl, syncGeom, onClose, onCopy, handleCopy]);

  if (!imageEl || !geom) return null;

  const renderedPct = clampImageWidthPercent((geom.width / geom.containerWidth) * 100);
  const activePct = draggingPct ?? widthPercent ?? renderedPct;

  const stepResize = (delta: number) => {
    const base = widthPercent ?? renderedPct;
    const next = clampImageWidthPercent(Math.round((base + delta) / 5) * 5);
    imageEl.style.width = `${next}%`;
    imageEl.style.maxHeight = "none";
    imageEl.style.height = "auto";
    onCommitWidth(next);
    requestAnimationFrame(syncGeom);
  };

  const resetAdaptive = () => {
    imageEl.style.removeProperty("width");
    imageEl.style.removeProperty("max-height");
    imageEl.style.removeProperty("height");
    onCommitWidth(null);
    requestAnimationFrame(syncGeom);
  };

  const handleStartDrag = (event: React.PointerEvent<HTMLButtonElement>) => {
    if (!canResize) return;
    event.preventDefault();
    event.stopPropagation();

    const handleEl = event.currentTarget;
    const pointerId = event.pointerId;
    try {
      handleEl.setPointerCapture(pointerId);
    } catch {
      // 某些环境不支持 pointer capture，自动回退 window 监听
    }

    const startX = event.clientX;
    const startY = event.clientY;
    const startRect = imageEl.getBoundingClientRect();
    const startW = Math.max(40, startRect.width);
    const startH = Math.max(40, startRect.height);
    const aspect = startW / startH;
    const baseW = Math.max(
      120,
      containerEl?.clientWidth || imageEl.parentElement?.clientWidth || window.innerWidth - 32,
    );
    // 居中图片（mx-auto）向右侧拖动时左右对称伸缩，横向位移 ×2 才能让手柄 1:1 紧贴手指/光标
    const isCentered = imageEl.classList.contains("mx-auto");

    let latestPct = clampImageWidthPercent((startW / baseW) * 100);
    let hasMoved = false;
    let pendingClientX = startX;
    let pendingClientY = startY;
    let rafId = 0;

    // 拖拽缩放期间临时关闭最近滚动容器的 CSS scroll-anchoring，防止浏览器反复补偿滚动引发相邻图片跳动闪烁
    let scrollHost: HTMLElement | null = imageEl.parentElement;
    while (scrollHost && scrollHost !== document.body) {
      const oy = window.getComputedStyle(scrollHost).overflowY;
      if (oy === "auto" || oy === "scroll") break;
      scrollHost = scrollHost.parentElement;
    }
    const prevOverflowAnchor = scrollHost ? scrollHost.style.overflowAnchor : "";
    if (scrollHost) scrollHost.style.overflowAnchor = "none";

    draggingRef.current = true;
    setDraggingPct(latestPct);

    const applyDragFrame = () => {
      rafId = 0;
      const rawDx = pendingClientX - startX;
      const dy = pendingClientY - startY;
      const dx = isCentered ? rawDx * 2 : rawDx;
      const dyW = dy * aspect;
      // 同向沿主分量跟手缩放；异向时平滑折中，彻底消除 45° 对角线附近正负号突变导致的忽大忽小
      const deltaW = dx * dyW >= 0 ? (Math.abs(dx) >= Math.abs(dyW) ? dx : dyW) : (dx + dyW) * 0.5;
      const targetPx = Math.max(baseW * 0.2, Math.min(baseW, startW + deltaW));
      const nextPct = clampImageWidthPercent((targetPx / baseW) * 100);
      if (nextPct !== latestPct || imageEl.style.width !== `${nextPct}%`) {
        latestPct = nextPct;
        imageEl.style.width = `${latestPct}%`;
        imageEl.style.maxHeight = "none";
        imageEl.style.height = "auto";
        setDraggingPct(latestPct);
        setGeom(readGeometry(imageEl, containerEl));
      }
    };

    const onMove = (moveEvent: PointerEvent) => {
      if (moveEvent.pointerId !== pointerId) return;
      moveEvent.preventDefault();
      pendingClientX = moveEvent.clientX;
      pendingClientY = moveEvent.clientY;
      if (!hasMoved && Math.hypot(pendingClientX - startX, pendingClientY - startY) < 2) return;
      hasMoved = true;
      if (!rafId) {
        rafId = requestAnimationFrame(applyDragFrame);
      }
    };

    const onEnd = (endEvent: PointerEvent) => {
      if (endEvent.pointerId !== pointerId) return;
      if (rafId) {
        cancelAnimationFrame(rafId);
        rafId = 0;
      }
      if (hasMoved) {
        applyDragFrame();
      }
      if (scrollHost) {
        scrollHost.style.overflowAnchor = prevOverflowAnchor;
      }
      try {
        if (handleEl.hasPointerCapture(pointerId)) {
          handleEl.releasePointerCapture(pointerId);
        }
      } catch {
        // 忽略释放异常
      }
      window.removeEventListener("pointermove", onMove);
      window.removeEventListener("pointerup", onEnd);
      window.removeEventListener("pointercancel", onEnd);
      draggingRef.current = false;
      setDraggingPct(null);
      if (hasMoved) {
        onCommitWidth(latestPct);
      }
      requestAnimationFrame(syncGeom);
    };

    window.addEventListener("pointermove", onMove, { passive: false });
    window.addEventListener("pointerup", onEnd);
    window.addEventListener("pointercancel", onEnd);
  };

  const toolbarTop =
    geom.top >= 56
      ? Math.max(8, geom.top - 42)
      : Math.min(window.innerHeight - 48, Math.max(8, geom.top + 8));
  const preferredLeft = geom.left + (geom.width - toolbarWidth) / 2;
  const toolbarLeft = Math.max(8, Math.min(window.innerWidth - toolbarWidth - 8, preferredLeft));

  const handleLeft = Math.max(8, Math.min(window.innerWidth - 32, geom.right - 14));
  const handleTop = Math.max(8, Math.min(window.innerHeight - 32, geom.bottom - 14));

  return createPortal(
    <>
      {/* 顶部紧凑操作条：等比缩放 + 大图 + 标注 + 删除 */}
      <div
        ref={toolbarRef}
        className="floral-rich-img-toolbar floral-inline-img-overlay"
        style={{ top: `${toolbarTop}px`, left: `${toolbarLeft}px` }}
        onMouseDown={(e) => e.preventDefault()}
        onPointerDown={(e) => e.stopPropagation()}
      >
        {canResize && (
          <>
            <button
              type="button"
              onClick={() => stepResize(-10)}
              disabled={activePct <= 20}
              title="等比缩小 10%"
              className="disabled:opacity-35"
              style={{ padding: "4px 7px" }}
            >
              <svg
                width="12"
                height="12"
                viewBox="0 0 16 16"
                fill="none"
                stroke="currentColor"
                strokeWidth="1.8"
                strokeLinecap="round"
              >
                <path d="M3.5 8h9" />
              </svg>
            </button>
            <span
              className="px-1 min-w-[34px] text-center text-[11px] font-mono text-ink-soft tabular-nums select-none"
              title="当前图片占正文宽度比例"
            >
              {activePct}%
            </span>
            <button
              type="button"
              onClick={() => stepResize(10)}
              disabled={activePct >= 100}
              title="等比放大 10%"
              className="disabled:opacity-35"
              style={{ padding: "4px 7px" }}
            >
              <svg
                width="12"
                height="12"
                viewBox="0 0 16 16"
                fill="none"
                stroke="currentColor"
                strokeWidth="1.8"
                strokeLinecap="round"
              >
                <path d="M8 3.5v9M3.5 8h9" />
              </svg>
            </button>
            <button
              type="button"
              onClick={resetAdaptive}
              disabled={widthPercent === null && draggingPct === null}
              title={
                widthPercent === null && draggingPct === null
                  ? "当前为自适应比例"
                  : "恢复自适应长宽"
              }
              className="disabled:opacity-45"
              style={{ padding: "4px 7px" }}
            >
              <span>适应</span>
            </button>
            <span className="w-[1px] h-3.5 bg-paper-deep/70 mx-0.5 shrink-0" aria-hidden="true" />
          </>
        )}

        {onCopy && (
          <button
            type="button"
            onClick={() => void handleCopy()}
            disabled={copying}
            title="复制图片（Ctrl+C）"
            className="disabled:opacity-45"
            style={{ padding: "4px 8px" }}
          >
            {copied ? (
              <svg
                width="12.5"
                height="12.5"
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
                width="12.5"
                height="12.5"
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
            <span>{copied ? "已复制" : "复制"}</span>
          </button>
        )}

        {onPreview && (
          <button
            type="button"
            onClick={() => {
              onClose();
              onPreview();
            }}
            title="全屏灯箱查看大图"
            style={{ padding: "4px 8px" }}
          >
            <svg
              width="12.5"
              height="12.5"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              strokeWidth="2"
              strokeLinecap="round"
              strokeLinejoin="round"
            >
              <circle cx="11" cy="11" r="7" />
              <path d="m21 21-4.35-4.35M11 8v6M8 11h6" />
            </svg>
            <span>大图</span>
          </button>
        )}

        {onEdit && (
          <button
            type="button"
            onClick={() => {
              onClose();
              onEdit();
            }}
            title="涂鸦、框选与文字标注"
            style={{ padding: "4px 8px" }}
          >
            <svg
              width="12.5"
              height="12.5"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              strokeWidth="2"
              strokeLinecap="round"
              strokeLinejoin="round"
            >
              <path d="M12 20h9" />
              <path d="M16.5 3.5a2.121 2.121 0 0 1 3 3L7 19l-4 1 1-4L16.5 3.5z" />
            </svg>
            <span>标注</span>
          </button>
        )}

        {onDelete && (
          <button
            type="button"
            className="danger"
            onClick={onDelete}
            title="删除图片（Backspace / Delete）"
            style={{ padding: "4px 7px" }}
          >
            <svg
              width="12.5"
              height="12.5"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              strokeWidth="2"
              strokeLinecap="round"
              strokeLinejoin="round"
            >
              <polyline points="3 6 5 6 21 6" />
              <path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6" />
            </svg>
          </button>
        )}
      </div>

      {/* 右下角可拖拽等比例缩放手柄 */}
      {canResize && (
        <>
          <button
            type="button"
            aria-label="拖拽等比例缩放图片"
            title="按住拖拉等比例缩放图片"
            onPointerDown={handleStartDrag}
            onMouseDown={(e) => e.preventDefault()}
            className="floral-img-resize-handle floral-inline-img-overlay"
            style={{
              left: `${handleLeft}px`,
              top: `${handleTop}px`,
            }}
          >
            <svg
              width="12"
              height="12"
              viewBox="0 0 12 12"
              fill="none"
              stroke="currentColor"
              strokeWidth="1.6"
              strokeLinecap="round"
              strokeLinejoin="round"
            >
              <path d="M2.5 2.5l7 7M9.5 5.5v4h-4" />
            </svg>
          </button>
          {draggingPct !== null && (
            <div
              className="floral-inline-img-overlay fixed z-[965] px-2 py-0.5 rounded-full bg-bamboo text-cloud text-[11px] font-mono tabular-nums shadow-md pointer-events-none"
              style={{
                left: `${Math.max(8, Math.min(window.innerWidth - 56, handleLeft - 14))}px`,
                top: `${Math.max(8, handleTop - 28)}px`,
              }}
            >
              {draggingPct}%
            </div>
          )}
        </>
      )}
    </>,
    document.body,
  );
}
