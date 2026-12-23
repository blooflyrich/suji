import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import {
  BACK_TO_TOP_HIDE_SCROLL_PX,
  BACK_TO_TOP_MIN_SCROLLABLE_PX,
  BACK_TO_TOP_SHOW_SCROLL_PX,
  BackToTopButton,
  computeBackToTopVisible,
  resolveCombinedBackToTopVisible,
} from "./BackToTopButton";

describe("BackToTopButton visibility logic", () => {
  it("never shows for short content below minimum scrollable range", () => {
    const shortMetrics = {
      scrollTop: BACK_TO_TOP_SHOW_SCROLL_PX + 100,
      scrollHeight: 600 + BACK_TO_TOP_MIN_SCROLLABLE_PX - 1,
      clientHeight: 600,
    };
    expect(computeBackToTopVisible(shortMetrics, false)).toBe(false);
    expect(computeBackToTopVisible(shortMetrics, true)).toBe(false);
  });

  it("applies hysteresis thresholds for long content", () => {
    const make = (scrollTop: number) => ({
      scrollTop,
      scrollHeight: 600 + BACK_TO_TOP_MIN_SCROLLABLE_PX + 400,
      clientHeight: 600,
    });

    expect(computeBackToTopVisible(make(BACK_TO_TOP_SHOW_SCROLL_PX), false)).toBe(false);
    expect(computeBackToTopVisible(make(BACK_TO_TOP_SHOW_SCROLL_PX + 1), false)).toBe(true);
    // Inside hysteresis band (281..420): stays hidden if hidden, stays visible if visible
    expect(computeBackToTopVisible(make(350), false)).toBe(false);
    expect(computeBackToTopVisible(make(350), true)).toBe(true);
    // Drops at or below hide threshold
    expect(computeBackToTopVisible(make(BACK_TO_TOP_HIDE_SCROLL_PX), true)).toBe(false);
  });

  it("resolves combined visibility across split-mode panes", () => {
    const shortPane = { scrollTop: 500, scrollHeight: 800, clientHeight: 600 };
    const longTop = { scrollTop: 100, scrollHeight: 2000, clientHeight: 600 };
    const longMid = { scrollTop: 340, scrollHeight: 2000, clientHeight: 600 };
    const longDeep = { scrollTop: 520, scrollHeight: 2000, clientHeight: 600 };

    expect(resolveCombinedBackToTopVisible([null, undefined, shortPane], false)).toBe(false);
    expect(resolveCombinedBackToTopVisible([longTop, longDeep], false)).toBe(true);
    expect(resolveCombinedBackToTopVisible([longTop, longMid], true)).toBe(true);
    expect(resolveCombinedBackToTopVisible([longTop, { ...longTop, scrollTop: 280 }], true)).toBe(
      false,
    );
  });

  it("renders accessible label, title, and hidden/visible state attributes", () => {
    const visibleHtml = renderToStaticMarkup(
      <BackToTopButton visible label="顶部" title="回到顶部" onClick={vi.fn()} />,
    );
    expect(visibleHtml).toContain("顶部");
    expect(visibleHtml).toContain('title="回到顶部"');
    expect(visibleHtml).toContain('aria-label="回到顶部"');
    expect(visibleHtml).toContain('aria-hidden="false"');
    expect(visibleHtml).toContain('tabindex="0"');
    expect(visibleHtml).toContain("pointer-events-auto");

    const hiddenHtml = renderToStaticMarkup(
      <BackToTopButton
        visible={false}
        label="顶部"
        title="回到顶部"
        isMobile
        liftForBottomCapsule
        onClick={vi.fn()}
      />,
    );
    expect(hiddenHtml).toContain('aria-hidden="true"');
    expect(hiddenHtml).toContain('tabindex="-1"');
    expect(hiddenHtml).toContain("pointer-events-none");
    expect(hiddenHtml).toContain("bottom-[76px]");
  });
});
