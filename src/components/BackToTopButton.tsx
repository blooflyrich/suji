import { memo } from "react";

export const BACK_TO_TOP_SHOW_SCROLL_PX = 420;
export const BACK_TO_TOP_HIDE_SCROLL_PX = 280;
export const BACK_TO_TOP_MIN_SCROLLABLE_PX = 560;

export interface ScrollViewportMetrics {
  scrollTop: number;
  scrollHeight: number;
  clientHeight: number;
}

export function readScrollViewportMetrics(el: HTMLElement | null): ScrollViewportMetrics | null {
  if (!el) return null;
  return {
    scrollTop: el.scrollTop,
    scrollHeight: el.scrollHeight,
    clientHeight: el.clientHeight,
  };
}

export function computeBackToTopVisible(
  metrics: ScrollViewportMetrics,
  currentlyVisible: boolean,
): boolean {
  const scrollable = metrics.scrollHeight - metrics.clientHeight;
  if (scrollable < BACK_TO_TOP_MIN_SCROLLABLE_PX) {
    return false;
  }
  const threshold = currentlyVisible ? BACK_TO_TOP_HIDE_SCROLL_PX : BACK_TO_TOP_SHOW_SCROLL_PX;
  return metrics.scrollTop > threshold;
}

export function resolveCombinedBackToTopVisible(
  viewports: readonly (ScrollViewportMetrics | null | undefined)[],
  currentlyVisible: boolean,
): boolean {
  let hasLongViewport = false;
  let maxScrollTop = 0;

  for (const vp of viewports) {
    if (!vp) continue;
    const scrollable = vp.scrollHeight - vp.clientHeight;
    if (scrollable >= BACK_TO_TOP_MIN_SCROLLABLE_PX) {
      hasLongViewport = true;
      if (vp.scrollTop > maxScrollTop) {
        maxScrollTop = vp.scrollTop;
      }
    }
  }

  if (!hasLongViewport) {
    return false;
  }
  const threshold = currentlyVisible ? BACK_TO_TOP_HIDE_SCROLL_PX : BACK_TO_TOP_SHOW_SCROLL_PX;
  return maxScrollTop > threshold;
}

export interface BackToTopButtonProps {
  visible: boolean;
  label: string;
  title: string;
  isMobile?: boolean;
  liftForBottomCapsule?: boolean;
  onClick: () => void;
}

/**
 * 素记宣纸/液态玻璃风格悬浮「▲ 顶部」回顶按钮：
 * - 常驻挂载，按滞回阈值平滑显隐；
 * - 点击阻止 mousedown 默认行为，零打扰编辑焦点；
 * - 避开桌面端右侧 5px 滚动条、底部状态栏及移动端底部预览胶囊。
 */
export const BackToTopButton = memo(function BackToTopButton({
  visible,
  label,
  title,
  isMobile = false,
  liftForBottomCapsule = false,
  onClick,
}: BackToTopButtonProps) {
  const positionClass = isMobile
    ? liftForBottomCapsule
      ? "right-4 bottom-[76px]"
      : "right-4 bottom-5"
    : "right-6 bottom-5";

  return (
    <button
      type="button"
      title={title}
      aria-label={title}
      aria-hidden={!visible}
      tabIndex={visible ? 0 : -1}
      onMouseDown={(event) => event.preventDefault()}
      onClick={onClick}
      className={`group floral-glass-pill floral-floating-capsule absolute z-20 ${positionClass} min-w-[46px] h-[46px] px-1.5 rounded-[13px] flex flex-col items-center justify-center gap-[3px] hover:border-bamboo/35 active:scale-95 transition-[opacity,transform,color,border-color,bottom] duration-200 ease-[cubic-bezier(0.22,1,0.36,1)] cursor-pointer select-none ${
        visible
          ? "opacity-100 translate-y-0 scale-100 pointer-events-auto"
          : "opacity-0 translate-y-3 scale-95 pointer-events-none"
      }`}
    >
      <svg
        width="13"
        height="8"
        viewBox="0 0 14 9"
        fill="currentColor"
        aria-hidden="true"
        className="text-ink/85 group-hover:text-bamboo transition-colors shrink-0"
      >
        <path d="M5.75 1.15 Q7 0.05 8.25 1.15 L12.85 6.45 Q13.8 7.55 12.35 7.95 L1.65 7.95 Q0.2 7.55 1.15 6.45 Z" />
      </svg>
      <span className="text-[11px] font-medium leading-none tracking-[0.02em] text-ink-soft group-hover:text-bamboo transition-colors whitespace-nowrap">
        {label}
      </span>
    </button>
  );
});
