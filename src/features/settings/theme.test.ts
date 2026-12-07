import { describe, expect, it } from "vitest";
import { resolveFontStack, sanitizeCustomFontList } from "./theme";

describe("PC 字体配置解析与清洗", () => {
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
