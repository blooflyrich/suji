import { describe, expect, it } from "vitest";
import {
  PAPER_THEMES,
  migrateLegacyAppearance,
  resolveFontStack,
  resolvePaperThemeForMode,
  sanitizeCustomFontList,
} from "./theme";

describe("PC 字体与纸色/莫奈配置解析", () => {
  it("PAPER_THEMES 仅包含 5 款静态东方纸色且不含 monet", () => {
    expect(PAPER_THEMES.map((p) => p.id)).toEqual([
      "xuan",
      "frost",
      "bamboo-mist",
      "parchment-dark",
      "pine-ink",
    ]);
  });

  it("migrateLegacyAppearance 自动无损迁移旧 paperTheme=monet 并保持常规纸色不变", () => {
    expect(
      migrateLegacyAppearance({ theme: "light", paperTheme: "monet", monetTintPaper: false }),
    ).toEqual({
      paperTheme: "xuan",
      accentMode: "monet",
      monetTintPaper: false,
      migrated: true,
    });
    expect(
      migrateLegacyAppearance({ theme: "dark", paperTheme: "monet", monetTintPaper: true }),
    ).toEqual({
      paperTheme: "pine-ink",
      accentMode: "monet",
      monetTintPaper: true,
      migrated: true,
    });
    expect(
      migrateLegacyAppearance({ theme: "light", paperTheme: "frost", accentMode: "monet" }),
    ).toEqual({
      paperTheme: "frost",
      accentMode: "monet",
      monetTintPaper: false,
      migrated: false,
    });
    expect(resolvePaperThemeForMode("dark", "monet").resolvedPaper).toBe("pine-ink");
  });
  it("harmony 返回 null 以使用默认鸿蒙黑体，system/serif 返回对应字体栈", () => {
    expect(resolveFontStack(undefined)).toBeNull();
    expect(resolveFontStack("harmony")).toBeNull();
    expect(resolveFontStack("system")).toContain("Microsoft YaHei");
    expect(resolveFontStack("serif")).toContain("Source Han Serif SC");
  });

  it("custom 模式支持单字体与逗号字体列表，并自动防御 CSS 注入字符", () => {
    expect(resolveFontStack("custom", "")).toBeNull();
    expect(resolveFontStack("custom", "LXGW WenKai")).toContain('"LXGW WenKai"');
    expect(resolveFontStack("custom", "Consolas, sans-serif")).toBe(
      '"Consolas", sans-serif, -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", system-ui, sans-serif',
    );
    expect(sanitizeCustomFontList('Arial"; body { color: red }')).toBe('"Arial body  color: red"');
  });
});
