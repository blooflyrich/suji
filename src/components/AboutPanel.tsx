import { getVersion } from "@tauri-apps/api/app";
import { openUrl } from "@tauri-apps/plugin-opener";
import { memo, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { UpdateSettingsSection } from "../features/update/UpdateSettingsSection";
import { useRuntimeCapabilities } from "../features/platform/capabilities";
import contributorsData from "../generated/contributors.json";
import { SujiLogo } from "./SujiLogo";
import { showToast } from "./Toast";

interface Contributor {
  login: string;
  avatar_url: string;
  html_url: string;
}

const contributors = contributorsData as Contributor[];

const REPO_URL = "https://github.com/blooflyrich/suji";
const UPSTREAM_URL = "https://github.com/Achilng/floral-notepaper";
const COMMUNITY_GROUP_ID = "1093040272";

const FEATURE_PILLS = [
  "纯本地无云",
  "宣纸肌理",
  "东方印签",
  "双列瀑布流",
  "局域网加密同步",
  "原位长图与批注",
] as const;

const STACK_PILLS = ["Tauri v2", "React 19", "Rust", "ChaCha20", "Konva", "KaTeX"] as const;

const ABOUT_TIPS = [
  "按 Ctrl+K 可全局全文快搜，输入 #标签 直达印签筛选，输入 > 执行快捷指令。",
  "在正文写下 #复盘 或 #交易/早盘，系统会自动解析为东方矿物色印签，跨端同步。",
  "点击笔记内任意图片即可直接拖动右下角手柄等比例缩放，再点进入高清缩放灯箱。",
  "在设置中可自由切换 6 套东方纸色（含壁纸莫奈取色）与 3 档宣纸肌理质感，并同步联动悬浮窗与桌面便签。",
  "长图分享支持自定义底部落款、右下角印章文字（竹青/朱砂红）以及斜向防盗轻水印。",
] as const;

interface AboutPanelProps {
  onClose: () => void;
  active?: boolean;
}

let cachedAppVersion = "";

export function preloadAboutVersion(): Promise<string> {
  if (cachedAppVersion) return Promise.resolve(cachedAppVersion);
  return getVersion()
    .then((v) => {
      cachedAppVersion = v;
      return v;
    })
    .catch(() => "");
}

export const AboutPanel = memo(function AboutPanel({ onClose, active = true }: AboutPanelProps) {
  const { t } = useTranslation();
  const capabilities = useRuntimeCapabilities();
  const [version, setVersion] = useState(cachedAppVersion);
  const [groupCopied, setGroupCopied] = useState(false);

  const handleCopyGroupId = useCallback(async () => {
    let ok = false;
    try {
      await navigator.clipboard.writeText(COMMUNITY_GROUP_ID);
      ok = true;
    } catch {
      try {
        const ta = document.createElement("textarea");
        ta.value = COMMUNITY_GROUP_ID;
        ta.style.position = "fixed";
        ta.style.opacity = "0";
        document.body.appendChild(ta);
        ta.focus();
        ta.select();
        ok = document.execCommand("copy");
        document.body.removeChild(ta);
      } catch {
        ok = false;
      }
    }
    if (ok) {
      setGroupCopied(true);
      showToast(`已复制交流群号 ${COMMUNITY_GROUP_ID}`, "info");
      window.setTimeout(() => setGroupCopied(false), 1800);
    } else {
      showToast(`交流群号：${COMMUNITY_GROUP_ID}`, "info");
    }
  }, []);

  useEffect(() => {
    let mounted = true;
    void preloadAboutVersion().then((v) => {
      if (mounted && v) setVersion(v);
    });
    return () => {
      mounted = false;
    };
  }, []);

  const tipText = useMemo(
    () => ABOUT_TIPS[Math.floor(Math.random() * ABOUT_TIPS.length)] ?? ABOUT_TIPS[0],
    [],
  );

  const tipContainerRef = useRef<HTMLDivElement>(null);
  const tipInnerRef = useRef<HTMLSpanElement>(null);
  const [tipScrollable, setTipScrollable] = useState(false);
  const [tipScrollOffset, setTipScrollOffset] = useState("0px");

  const checkTipOverflow = useCallback(() => {
    const container = tipContainerRef.current;
    const inner = tipInnerRef.current;
    if (!container || !inner) return;
    const overflow = inner.scrollWidth - container.clientWidth;
    if (overflow > 0) {
      setTipScrollable(true);
      setTipScrollOffset(`-${overflow}px`);
    } else {
      setTipScrollable(false);
    }
  }, []);

  useEffect(() => {
    if (!active) return;
    // 等 240ms GPU 滑入动画完全结束后再测量底部跑马灯宽度，避免打开第一帧触发同步回流掉帧
    const timer = window.setTimeout(checkTipOverflow, 240);
    return () => window.clearTimeout(timer);
  }, [active, tipText, checkTipOverflow]);

  return (
    <aside className="w-[360px] h-full shrink-0 border-l border-paper-deep/30 bg-cloud/92 backdrop-blur-sm flex flex-col">
      <div className="flex items-center justify-between h-11 px-4 border-b border-paper-deep/25 shrink-0">
        <h2 className="text-[13px] font-display font-medium text-ink-soft">
          {t("about.title", { defaultValue: "关于" })}
        </h2>
        <button
          type="button"
          onClick={onClose}
          className="w-7 h-7 flex items-center justify-center rounded-lg text-ink-ghost hover:text-ink-soft hover:bg-paper-warm transition-colors cursor-pointer"
          title={t("about.closeTitle", { defaultValue: "关闭关于" })}
        >
          <svg
            width="12"
            height="12"
            viewBox="0 0 12 12"
            fill="none"
            stroke="currentColor"
            strokeWidth="1.5"
            strokeLinecap="round"
          >
            <path d="M2 2l8 8M10 2l-8 8" />
          </svg>
        </button>
      </div>

      <div className="flex-1 overflow-y-auto scrollbar-hidden px-4 py-4 space-y-4">
        {/* 东方牌记品牌卡片 */}
        <section className="floral-apple-card relative rounded-2xl p-4 space-y-3 overflow-hidden">
          <div className="flex items-start justify-between gap-3">
            <div className="flex items-center gap-3 min-w-0">
              <SujiLogo
                size={44}
                className={
                  capabilities.mobile
                    ? "shrink-0"
                    : "shrink-0 drop-shadow-[0_3px_8px_rgba(32,58,42,0.14)]"
                }
              />
              <div className="min-w-0">
                <div className="flex items-center gap-2 flex-wrap">
                  <h3 className="text-[18px] font-serif font-bold text-ink tracking-wide leading-tight">
                    {t("about.productName", { defaultValue: "素记" })}
                  </h3>
                  {version && (
                    <span className="inline-flex items-center leading-none px-1.5 py-[2.5px] rounded-md bg-bamboo/12 text-bamboo text-[10px] font-mono tabular-nums font-medium">
                      v{version}
                    </span>
                  )}
                </div>
                <p className="text-[11px] text-ink-faint font-body mt-0.5">
                  Suji · 素纸轻记 · {capabilities.mobile ? "Android 端" : "Windows 桌面端"}
                </p>
              </div>
            </div>
            <span className="inline-flex items-center leading-none px-2 py-[3px] rounded-full border border-paper-deep/60 bg-paper/70 text-[9.5px] font-mono text-ink-ghost shrink-0">
              MIT
            </span>
          </div>

          <p className="text-[11.5px] leading-relaxed text-ink-soft font-body">
            纯本地、无账号、无云端的 Windows &amp; Android
            双端笔记与便签。数据完全保存在你的本地设备中，局域网内端到端加密同步。
          </p>

          <div className="flex flex-wrap gap-1.5 pt-0.5">
            {FEATURE_PILLS.map((label) => (
              <span
                key={label}
                className="inline-flex items-center leading-none px-2 py-[3.5px] rounded-full bg-paper/85 border border-paper-deep/45 text-[10px] font-body text-ink-faint"
              >
                {label}
              </span>
            ))}
          </div>
        </section>

        {capabilities.inAppUpdates && <UpdateSettingsSection mode="checkOnly" active={active} />}

        {/* 快捷链接与交流群卡片 */}
        <section className="rounded-2xl border border-paper-deep/40 bg-paper-warm/35 divide-y divide-paper-deep/25 overflow-hidden">
          <button
            type="button"
            onClick={() => void handleCopyGroupId()}
            className="w-full px-3.5 py-2.5 flex items-center justify-between gap-2 text-left hover:bg-bamboo-mist/45 transition-colors cursor-pointer group"
          >
            <div className="min-w-0">
              <div className="flex items-center gap-1.5">
                <span className="text-[12px] font-body text-ink-soft group-hover:text-bamboo transition-colors">
                  用户交流群
                </span>
                <span className="inline-flex items-center leading-none px-1.5 py-[2px] rounded bg-bamboo/12 text-bamboo text-[9.5px] font-mono">
                  QQ 群
                </span>
              </div>
              <div className="text-[11px] font-mono tabular-nums text-ink-faint mt-0.5">
                {COMMUNITY_GROUP_ID}
              </div>
            </div>
            <span
              className={`inline-flex items-center leading-none px-2 py-[3.5px] rounded-full text-[10.5px] font-body border shrink-0 transition-colors ${
                groupCopied
                  ? "border-bamboo/55 bg-bamboo-mist text-bamboo font-medium"
                  : "border-paper-deep/55 bg-paper/75 text-ink-faint group-hover:text-bamboo group-hover:border-bamboo/45"
              }`}
            >
              {groupCopied ? "已复制 ✓" : "复制群号"}
            </span>
          </button>
          {[
            {
              label: t("about.github", { defaultValue: "GitHub 开源仓库" }),
              sub: "blooflyrich/suji",
              url: REPO_URL,
            },
            {
              label: "版本发布与更新日志",
              sub: "Releases · 双端安装包",
              url: `${REPO_URL}/releases`,
            },
            {
              label: t("about.feedback", { defaultValue: "反馈问题" }),
              sub: "Issues",
              url: `${REPO_URL}/issues`,
            },
            {
              label: t("about.license", { defaultValue: "开源许可证" }),
              sub: "MIT License",
              url: `${REPO_URL}/blob/main/LICENSE`,
            },
          ].map((item) => (
            <button
              key={item.url}
              type="button"
              onClick={() => void openUrl(item.url)}
              className="w-full px-3.5 py-2.5 flex items-center justify-between gap-2 text-left hover:bg-bamboo-mist/45 transition-colors cursor-pointer group"
            >
              <div className="min-w-0">
                <div className="text-[12px] font-body text-ink-soft group-hover:text-bamboo transition-colors">
                  {item.label}
                </div>
                <div className="text-[10px] font-mono text-ink-ghost truncate">{item.sub}</div>
              </div>
              <svg
                width="12"
                height="12"
                viewBox="0 0 16 16"
                fill="none"
                stroke="currentColor"
                strokeWidth="1.6"
                strokeLinecap="round"
                strokeLinejoin="round"
                className="text-ink-ghost group-hover:text-bamboo shrink-0 transition-colors"
              >
                <path d="M6 3h7v7M13 3L3 13" />
              </svg>
            </button>
          ))}
        </section>

        {/* 技术栈与开源致谢 */}
        <section className="rounded-2xl border border-paper-deep/40 bg-paper-warm/30 p-3.5 space-y-2.5">
          <div className="flex items-center justify-between">
            <h3 className="text-[11px] font-display font-medium text-ink-faint">核心技术栈</h3>
            <span className="text-[10px] font-mono text-ink-ghost">100% Local-First</span>
          </div>
          <div className="flex flex-wrap gap-1.5">
            {STACK_PILLS.map((tech) => (
              <span
                key={tech}
                className="inline-flex items-center leading-none px-2 py-[3px] rounded-md bg-paper/80 border border-paper-deep/45 text-[10px] font-mono text-ink-faint"
              >
                {tech}
              </span>
            ))}
          </div>
          <div className="pt-2 border-t border-paper-deep/25 space-y-2">
            <div className="flex items-center justify-between gap-2">
              <span className="text-[11px] font-body text-ink-faint">
                {t("about.contributors", { defaultValue: "上游致谢与贡献者" })}
              </span>
              <button
                type="button"
                onClick={() => void openUrl(UPSTREAM_URL)}
                className="text-[10px] font-mono text-bamboo/85 hover:text-bamboo underline underline-offset-2 cursor-pointer"
              >
                Achilng/floral-notepaper
              </button>
            </div>
            <div className="flex flex-wrap gap-1.5">
              {contributors.map((c) => (
                <button
                  key={c.login}
                  type="button"
                  onClick={() => void openUrl(c.html_url)}
                  className="flex items-center gap-1.5 group cursor-pointer rounded-full px-2 py-0.5 bg-paper/75 border border-paper-deep/40 hover:border-bamboo/40 transition-colors"
                  title={c.login}
                >
                  <img
                    src={c.avatar_url}
                    alt={c.login}
                    loading="lazy"
                    decoding="async"
                    className="w-4 h-4 rounded-full"
                  />
                  <span className="text-[10px] text-ink-faint group-hover:text-bamboo transition-colors">
                    {c.login}
                  </span>
                </button>
              ))}
            </div>
          </div>
        </section>

        <p className="text-[10px] text-center text-ink-ghost/80 font-body pb-1">
          Copyright © 2026 Suji (素记) · MIT License
        </p>
      </div>

      <div className="flex items-center px-4 h-7 border-t border-paper-deep/20 bg-paper/30 shrink-0 overflow-hidden">
        <span className="text-[10px] text-ink-ghost font-body shrink-0 mr-1">
          {t("about.tipPrefix", { defaultValue: "小技巧：" })}
        </span>
        <div ref={tipContainerRef} className="flex-1 overflow-hidden min-w-0 flex items-center">
          <span
            ref={tipInnerRef}
            className={`text-[10px] text-ink-ghost font-body whitespace-nowrap inline-block ${active && tipScrollable ? "animate-tip-marquee" : ""}`}
            style={
              active && tipScrollable
                ? { ["--tip-scroll-offset" as string]: tipScrollOffset }
                : undefined
            }
          >
            {tipText}
          </span>
        </div>
      </div>
    </aside>
  );
});
