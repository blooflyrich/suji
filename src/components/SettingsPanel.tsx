import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { openUrl } from "@tauri-apps/plugin-opener";
import { memo, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import {
  checkGlobalShortcut,
  chooseBackgroundImage,
  listSystemFonts,
} from "../features/settings/api";
import { cleanAllUnusedImages } from "../features/images/api";
import { ocrBackfillStatus, ocrReprocessLegacy } from "../features/notes/api";
import type { OcrBackfillStatus } from "../features/notes/types";
import { UpdateSettingsSection } from "../features/update/UpdateSettingsSection";
import { SyncSettingsSection } from "../features/sync/SyncSettingsSection";
import { McpSettingsSection } from "../features/mcp/McpSettingsSection";
import { exportFullBackup, formatByteSize } from "../features/backup/api";
import { useRuntimeCapabilities } from "../features/platform/capabilities";
import {
  getQuickScreenshotState,
  hasFloatingBubblePermission,
  isFloatingBubbleEnabled,
  isFloatingBubbleSupported,
  isIgnoringBatteryOptimizations,
  openBatteryOptimizationSettings,
  openQuickScreenshotSettings,
  setFloatingBubbleEnabled,
  type QuickScreenshotState,
} from "../features/platform/floatingBubble";
import type {
  AccentMode,
  AppConfig,
  BackgroundFit,
  DefaultNoteKind,
  FontChoice,
  PaperTexture,
  PaperThemeId,
  ReadingWidth,
  ThemeOption,
  TileColorMode,
  ViewMode,
} from "../features/settings/types";
import {
  formatHeldKeys,
  hotkeyToConfigString,
  isValidGlobalShortcut,
  shortcutPlatform,
} from "../features/settings/shortcutRecorder";
import { useShortcutRecorder } from "../features/settings/useShortcutRecorder";
import { DEFAULT_TILE_COLOR, normalizeTileColor } from "../features/settings/tileColor";
import {
  PAPER_THEMES,
  applyFontConfig,
  applyLiquidGlassCards,
  applyPaperTexture,
  applyTheme,
  normalizeAccentMode,
  normalizePaperTexture,
  normalizePaperTheme,
  resolveFontStack,
  resolvePaperThemeForMode,
  watchSystemTheme,
} from "../features/settings/theme";
import {
  DESIGNER_MONET_PRESETS,
  getCachedMonetSeedHex,
  getManualMonetSeedHex,
  hslToHex,
  normalizeHexColor,
  parseHexRgb,
  refreshSystemMonetSeedHex,
  rgbToHsl,
  setManualMonetSeedHex,
} from "../features/settings/monet";
import { LOCALE_OPTIONS } from "../locales/locale-whitelist";
import { SlidingButtonGroup } from "./SlidingButtonGroup";
import { showToast } from "./Toast";

const HARMONY_FONT_LICENSE_URL = new URL("../assets/fonts/LICENSE_Fonts", import.meta.url).href;

interface SettingsPanelProps {
  config: AppConfig;
  onChange: (config: AppConfig) => void;
  onMigrateDataDir: () => void;
  onClose: () => void;
  active?: boolean;
  vaultCount?: number;
  categories?: string[];
  onRequestOpenVault?: () => void;
  onRequestSetupOrChangePin?: () => void;
  onOpenNoteHistory?: (noteId: string, snapshotId?: string) => void;
}

export const SettingsPanel = memo(function SettingsPanel({
  config,
  onChange,
  onMigrateDataDir,
  onClose,
  active = true,
  vaultCount = 0,
  categories = [],
  onRequestOpenVault,
  onRequestSetupOrChangePin,
  onOpenNoteHistory,
}: SettingsPanelProps) {
  const { t } = useTranslation();
  const capabilities = useRuntimeCapabilities();
  const [floatingEnabled, setFloatingEnabled] = useState(() => isFloatingBubbleEnabled());
  const [floatingPermGranted, setFloatingPermGranted] = useState(() =>
    hasFloatingBubblePermission(),
  );
  const [quickShotState, setQuickShotState] = useState<QuickScreenshotState>(() =>
    getQuickScreenshotState(),
  );
  const [batteryUnrestricted, setBatteryUnrestricted] = useState(() =>
    isIgnoringBatteryOptimizations(),
  );
  const [backupBusy, setBackupBusy] = useState(false);
  const [backupMessage, setBackupMessage] = useState<string | null>(null);
  const [backupError, setBackupError] = useState<string | null>(null);
  const [cleanBusy, setCleanBusy] = useState(false);
  const [cleanMessage, setCleanMessage] = useState<string | null>(null);
  const [cleanError, setCleanError] = useState<string | null>(null);
  const [wallpaperExpanded, setWallpaperExpanded] = useState(false);
  const [tileSettingsExpanded, setTileSettingsExpanded] = useState(false);
  const [customFontDraft, setCustomFontDraft] = useState(() => config.customFontFamily ?? "");
  const [systemFonts, setSystemFonts] = useState<string[]>([]);
  const [systemFontsLoading, setSystemFontsLoading] = useState(false);
  const [systemFontsLoaded, setSystemFontsLoaded] = useState(false);
  const [monetSeedHex, setMonetSeedHex] = useState(() => getCachedMonetSeedHex());
  const [monetIsManual, setMonetIsManual] = useState(() => Boolean(getManualMonetSeedHex()));
  const [monetRefreshing, setMonetRefreshing] = useState(false);
  const [monetStudioOpen, setMonetStudioOpen] = useState(false);
  const [monetHexDraft, setMonetHexDraft] = useState(() => getCachedMonetSeedHex());
  const [ocrStatus, setOcrStatus] = useState<OcrBackfillStatus | null>(null);
  const [ocrStatusBusy, setOcrStatusBusy] = useState(false);
  const [reprocessBusy, setReprocessBusy] = useState(false);
  const [reprocessError, setReprocessError] = useState<string | null>(null);

  const refreshOcrStatus = useCallback(async () => {
    if (!capabilities.desktopFeatures) return;
    setOcrStatusBusy(true);
    try {
      const next = await ocrBackfillStatus();
      setOcrStatus(next);
    } catch {
      // 忽略暂不可用状态
    } finally {
      setOcrStatusBusy(false);
    }
  }, [capabilities.desktopFeatures]);

  const handleReprocessLegacyOcr = useCallback(async () => {
    if (!capabilities.desktopFeatures || reprocessBusy) return;
    setReprocessBusy(true);
    setReprocessError(null);
    try {
      const next = await ocrReprocessLegacy();
      setOcrStatus(next);
    } catch (err) {
      setReprocessError(err instanceof Error ? err.message : String(err));
    } finally {
      setReprocessBusy(false);
    }
  }, [capabilities.desktopFeatures, reprocessBusy]);

  const handleExportBackup = async () => {
    if (backupBusy) return;
    setBackupBusy(true);
    setBackupError(null);
    setBackupMessage(null);
    try {
      const result = await exportFullBackup(capabilities.mobile);
      if (!result) return;
      const sizeText = formatByteSize(result.archiveBytes);
      setBackupMessage(
        capabilities.mobile
          ? `已打包 ${result.fileCount} 个文件（${sizeText}），请在系统分享面板中保存或发送`
          : `已备份 ${result.fileCount} 个文件（${sizeText}）→ ${result.path}`,
      );
    } catch (error) {
      const msg =
        error instanceof Error
          ? error.message
          : typeof error === "object" && error !== null && "message" in error
            ? String((error as { message?: unknown }).message ?? "导出备份失败")
            : String(error);
      setBackupError(`备份导出失败：${msg}`);
    } finally {
      setBackupBusy(false);
    }
  };

  const handleCleanAllUnusedImages = async () => {
    if (cleanBusy) return;
    setCleanBusy(true);
    setCleanError(null);
    setCleanMessage(null);
    try {
      const res = await cleanAllUnusedImages();
      if (res.removedCount > 0) {
        setCleanMessage(
          res.removedOrphanDirs > 0
            ? t("settings.storage.cleanResultWithOrphans", {
                scanned: res.scannedNotes,
                removed: res.removedCount,
                orphans: res.removedOrphanDirs,
                defaultValue:
                  "已扫描 {{scanned}} 篇活跃笔记，清理 {{removed}} 张未使用图片（含 {{orphans}} 个孤立目录）",
              })
            : t("settings.storage.cleanResult", {
                scanned: res.scannedNotes,
                removed: res.removedCount,
                defaultValue: "已扫描 {{scanned}} 篇活跃笔记，清理 {{removed}} 张未使用图片",
              }),
        );
      } else {
        setCleanMessage(
          t("settings.storage.cleanNone", {
            scanned: res.scannedNotes,
            defaultValue: "已扫描 {{scanned}} 篇活跃笔记，未发现需要清理的残留图片",
          }),
        );
      }
    } catch (error) {
      const msg =
        error instanceof Error
          ? error.message
          : typeof error === "object" && error !== null && "message" in error
            ? String((error as { message?: unknown }).message ?? "")
            : String(error);
      setCleanError(
        t("settings.storage.cleanFailed", {
          error: msg,
          defaultValue: "清理未使用图片失败：{{error}}",
        }),
      );
    } finally {
      setCleanBusy(false);
    }
  };

  const activeFontChoice: FontChoice =
    config.fontChoice === "system" ||
    config.fontChoice === "serif" ||
    config.fontChoice === "custom"
      ? config.fontChoice
      : "harmony";

  useEffect(() => {
    if (!active || !capabilities.desktopFeatures) return;
    let cancelled = false;
    let unlisten: (() => void) | undefined;
    void ocrBackfillStatus()
      .then((status) => {
        if (!cancelled) setOcrStatus(status);
      })
      .catch(() => {});
    void listen("ocr-status-changed", () => {
      if (cancelled) return;
      void ocrBackfillStatus()
        .then((status) => {
          if (!cancelled) setOcrStatus(status);
        })
        .catch(() => {});
    }).then((fn) => {
      if (cancelled) fn();
      else unlisten = fn;
    });
    return () => {
      cancelled = true;
      unlisten?.();
    };
  }, [active, capabilities.desktopFeatures, config.autoOcrEnabled]);

  useEffect(() => {
    setCustomFontDraft(config.customFontFamily ?? "");
  }, [config.customFontFamily]);

  useEffect(() => {
    if (
      !active ||
      activeFontChoice !== "custom" ||
      !capabilities.desktopFeatures ||
      systemFontsLoaded
    ) {
      return;
    }
    let cancelled = false;
    setSystemFontsLoading(true);
    listSystemFonts()
      .then((fonts) => {
        if (cancelled) return;
        setSystemFonts(fonts);
        setSystemFontsLoaded(true);
      })
      .catch(() => {
        if (!cancelled) setSystemFontsLoaded(true);
      })
      .finally(() => {
        if (!cancelled) setSystemFontsLoading(false);
      });
    return () => {
      cancelled = true;
      setSystemFontsLoading(false);
    };
  }, [active, activeFontChoice, capabilities.desktopFeatures, systemFontsLoaded]);

  useEffect(() => {
    if (!active) return;
    const syncMonet = () => {
      const next = getCachedMonetSeedHex();
      setMonetSeedHex(next);
      setMonetHexDraft(next);
      setMonetIsManual(Boolean(getManualMonetSeedHex()));
    };
    syncMonet();
    window.addEventListener("suji-monet-changed", syncMonet);
    return () => window.removeEventListener("suji-monet-changed", syncMonet);
  }, [active]);

  useEffect(() => {
    if (!capabilities.mobile || !active) return;
    const syncFloating = () => {
      setFloatingEnabled(isFloatingBubbleEnabled());
      setFloatingPermGranted(hasFloatingBubblePermission());
      setQuickShotState(getQuickScreenshotState());
      setBatteryUnrestricted(isIgnoringBatteryOptimizations());
    };
    syncFloating();
    window.addEventListener("floral-floating-changed", syncFloating);
    window.addEventListener("focus", syncFloating);
    return () => {
      window.removeEventListener("floral-floating-changed", syncFloating);
      window.removeEventListener("focus", syncFloating);
    };
  }, [capabilities.mobile, active]);

  const setConfigValue = <Key extends keyof AppConfig>(key: Key, value: AppConfig[Key]) => {
    onChange({ ...config, [key]: value });
  };

  const tileColorModes = useMemo<Array<{ value: TileColorMode; label: string }>>(
    () => [
      {
        value: "system",
        label: t("settings.tileColor.followTheme", { defaultValue: "跟随主题" }),
      },
      {
        value: "custom",
        label: t("settings.tileColor.custom", { defaultValue: "自定义" }),
      },
    ],
    [t],
  );
  const themeOptions = useMemo<Array<{ value: ThemeOption; label: string }>>(
    () => [
      { value: "light", label: t("settings.theme.light", { defaultValue: "浅色" }) },
      { value: "dark", label: t("settings.theme.dark", { defaultValue: "深色" }) },
      {
        value: "system",
        label: t("settings.theme.system", { defaultValue: "跟随系统" }),
      },
    ],
    [t],
  );
  const viewModes = useMemo<Array<{ value: ViewMode; label: string }>>(() => {
    const all: Array<{ value: ViewMode; label: string }> = [
      { value: "edit", label: t("settings.defaultView.edit", { defaultValue: "编辑" }) },
      { value: "split", label: t("settings.defaultView.split", { defaultValue: "分栏" }) },
      {
        value: "preview",
        label: t("settings.defaultView.preview", { defaultValue: "预览" }),
      },
    ];
    // 手机上「分栏」会降级为预览，直接隐藏这个无意义选项。
    return capabilities.mobile ? all.filter((option) => option.value !== "split") : all;
  }, [t, capabilities.mobile]);
  const backgroundFits = useMemo<Array<{ value: BackgroundFit; label: string }>>(
    () => [
      { value: "cover", label: t("settings.background.fit.cover", { defaultValue: "填充" }) },
      { value: "contain", label: t("settings.background.fit.contain", { defaultValue: "完整" }) },
      { value: "repeat", label: t("settings.background.fit.repeat", { defaultValue: "平铺" }) },
    ],
    [t],
  );
  const defaultNoteKindOptions = useMemo<Array<{ value: DefaultNoteKind; label: string }>>(
    () => [
      {
        value: "plain",
        label: t("settings.defaultNoteKind.plain", { defaultValue: "富文本（普通）" }),
      },
      {
        value: "markdown",
        label: t("settings.defaultNoteKind.markdown", { defaultValue: "Markdown" }),
      },
    ],
    [t],
  );
  const paperTextureOptions = useMemo<Array<{ value: PaperTexture; label: string }>>(
    () => [
      { value: "off", label: t("settings.paperTexture.off", { defaultValue: "素净" }) },
      { value: "subtle", label: t("settings.paperTexture.subtle", { defaultValue: "轻雅帘纹" }) },
      { value: "rich", label: t("settings.paperTexture.rich", { defaultValue: "古雅宣纹" }) },
    ],
    [t],
  );
  const localeOptions = useMemo(
    () =>
      LOCALE_OPTIONS.map(({ value, labelKey, defaultLabel }) => ({
        value,
        label: t(labelKey, { defaultValue: defaultLabel }),
      })),
    [t],
  );
  const fontChoiceOptions = useMemo<Array<{ value: FontChoice; label: string }>>(
    () => [
      { value: "harmony", label: t("settings.fontChoice.harmony", { defaultValue: "鸿蒙黑体" }) },
      { value: "system", label: t("settings.fontChoice.system", { defaultValue: "系统字体" }) },
      { value: "serif", label: t("settings.fontChoice.serif", { defaultValue: "书卷宋体" }) },
      { value: "custom", label: t("settings.fontChoice.custom", { defaultValue: "自定义" }) },
    ],
    [t],
  );
  const filteredSystemFonts = useMemo(() => {
    if (systemFonts.length === 0) return [];
    const q = customFontDraft.trim().toLowerCase();
    // 若当前值已精确命中某本机字体（或含逗号字体栈），仍展示列表方便继续切换
    const exactMatch = systemFonts.some((f) => f.toLowerCase() === q);
    const list =
      !q || q.includes(",") || exactMatch
        ? systemFonts
        : systemFonts.filter((f) => f.toLowerCase().includes(q));
    return list.slice(0, 80);
  }, [systemFonts, customFontDraft]);

  const currentPaperTexture = normalizePaperTexture(config.paperTexture);
  const currentAccentMode: AccentMode = normalizeAccentMode(config.accentMode);
  const currentMonetTintPaper = Boolean(config.monetTintPaper);
  const hasCustomWallpaper = Boolean(config.backgroundImagePath);

  return (
    <aside className="w-[360px] h-full shrink-0 border-l border-paper-deep/30 bg-cloud/92 backdrop-blur-sm flex flex-col">
      <div className="flex items-center justify-between h-11 px-4 border-b border-paper-deep/25 shrink-0">
        <div className="flex items-center gap-2">
          <h2 className="text-[13px] font-display font-medium text-ink-soft">
            {t("settings.title", { defaultValue: "应用设置" })}
          </h2>
          <span className="text-[10px] font-body px-1.5 py-0.5 rounded-md bg-paper-warm/80 text-ink-ghost border border-paper-deep/30">
            {capabilities.mobile ? "移动版" : "桌面版"}
          </span>
        </div>
        <button
          type="button"
          onClick={onClose}
          className="w-7 h-7 flex items-center justify-center rounded-lg text-ink-ghost hover:text-ink-soft hover:bg-paper-warm transition-colors cursor-pointer"
          title={t("settings.closeTitle", { defaultValue: "关闭设置" })}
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

      <div className="flex-1 overflow-y-auto scrollbar-hidden px-3.5 py-3.5 space-y-3.5">
        {/* 一、外观与宣纸质感 */}
        <section className="floral-apple-card rounded-2xl p-3.5 space-y-3">
          <SectionHeader title="外观与宣纸质感" subtitle="纸色、肌理与版心实时生效" />

          <div className="space-y-1.5">
            <label className="block text-[11px] font-body text-ink-faint">
              {t("settings.theme.label", { defaultValue: "明暗模式" })}
            </label>
            <SlidingButtonGroup
              options={themeOptions}
              value={config.theme}
              onChange={(v: ThemeOption) => {
                const currentPaper = normalizePaperTheme(config.paperTheme);
                const { resolvedPaper } = resolvePaperThemeForMode(v, currentPaper);
                onChange({
                  ...config,
                  theme: v,
                  paperTheme: resolvedPaper,
                });
                applyTheme(
                  v,
                  resolvedPaper,
                  currentPaperTexture,
                  currentAccentMode,
                  currentMonetTintPaper,
                );
                watchSystemTheme(
                  v,
                  resolvedPaper,
                  currentPaperTexture,
                  currentAccentMode,
                  currentMonetTintPaper,
                );
              }}
            />
          </div>

          <div className="space-y-1.5">
            <div className="flex items-center justify-between">
              <span className="text-[11px] font-body text-ink-faint">
                {t("settings.paperTheme.label", { defaultValue: "东方纸色" })}
              </span>
              <span className="text-[10px] font-body text-ink-ghost">
                {capabilities.mobile ? "同步联动悬浮窗" : "同步联动桌面便签"}
              </span>
            </div>
            <div className="grid grid-cols-3 gap-1.5">
              {PAPER_THEMES.map((palette) => {
                const activePaper = normalizePaperTheme(config.paperTheme);
                const isSelected = activePaper === palette.id;
                return (
                  <button
                    key={palette.id}
                    type="button"
                    onClick={() => {
                      const nextMode: ThemeOption = palette.mode;
                      onChange({
                        ...config,
                        theme: nextMode,
                        paperTheme: palette.id as PaperThemeId,
                      });
                      applyTheme(
                        nextMode,
                        palette.id,
                        currentPaperTexture,
                        currentAccentMode,
                        currentMonetTintPaper,
                      );
                      watchSystemTheme(
                        nextMode,
                        palette.id,
                        currentPaperTexture,
                        currentAccentMode,
                        currentMonetTintPaper,
                      );
                    }}
                    title={`${palette.name} · ${palette.subtitle}`}
                    className={`flex items-center gap-2 py-1.5 px-2 rounded-xl border transition-all cursor-pointer ${
                      isSelected
                        ? "border-bamboo bg-bamboo-mist/70 shadow-xs"
                        : "border-paper-deep/45 bg-paper/65 hover:border-bamboo/35"
                    }`}
                  >
                    <span
                      className="w-5 h-5 rounded-full flex items-center justify-center border shadow-xs relative overflow-hidden shrink-0"
                      style={{
                        backgroundColor: palette.paper,
                        borderColor: palette.paperDeep,
                      }}
                    >
                      <span
                        className="w-2.5 h-2.5 rounded-full"
                        style={{ backgroundColor: palette.accent }}
                      />
                    </span>
                    <span className="flex flex-col items-start min-w-0">
                      <span
                        className={`text-[11px] font-body leading-tight truncate ${
                          isSelected ? "text-bamboo font-medium" : "text-ink-soft"
                        }`}
                      >
                        {palette.name}
                      </span>
                      <span className="text-[9px] text-ink-ghost leading-tight truncate">
                        {palette.subtitle}
                      </span>
                    </span>
                  </button>
                );
              })}
            </div>
          </div>

          <div className="space-y-2 pt-1 border-t border-paper-deep/25">
            <div className="flex items-center justify-between">
              <span className="text-[11px] font-body text-ink-faint">
                {t("settings.monet.label", { defaultValue: "莫奈彩韵" })}
              </span>
              <span className="text-[10px] font-body text-ink-ghost">
                {t("settings.monet.hint", { defaultValue: "强调色与卡片折射" })}
              </span>
            </div>
            <SlidingButtonGroup
              options={[
                {
                  value: "paper" as AccentMode,
                  label: t("settings.monet.modePaper", { defaultValue: "跟随纸色" }),
                },
                {
                  value: "monet" as AccentMode,
                  label: t("settings.monet.modeMonet", { defaultValue: "莫奈彩韵" }),
                },
              ]}
              value={currentAccentMode}
              onChange={(nextAccent: AccentMode) => {
                const nextPaper = normalizePaperTheme(config.paperTheme);
                onChange({
                  ...config,
                  paperTheme: nextPaper,
                  accentMode: nextAccent,
                  monetTintPaper: currentMonetTintPaper,
                });
                applyTheme(
                  config.theme,
                  nextPaper,
                  currentPaperTexture,
                  nextAccent,
                  currentMonetTintPaper,
                );
                watchSystemTheme(
                  config.theme,
                  nextPaper,
                  currentPaperTexture,
                  nextAccent,
                  currentMonetTintPaper,
                );
                window.dispatchEvent(
                  new CustomEvent("suji-monet-changed", { detail: monetSeedHex }),
                );
              }}
            />
            {currentAccentMode === "monet" &&
              (() => {
                const activePaper = normalizePaperTheme(config.paperTheme);
                const matchedPreset = monetIsManual
                  ? DESIGNER_MONET_PRESETS.find(
                      (p) => p.hex.toLowerCase() === monetSeedHex.toLowerCase(),
                    )
                  : null;
                const [seedR, seedG, seedB] = parseHexRgb(monetSeedHex);
                const [seedH, seedS] = rgbToHsl(seedR, seedG, seedB);
                const currentHue = Math.round(seedS < 3 ? 210 : seedH);
                const currentChroma = Math.round(Math.min(68, Math.max(0, seedS)));

                const commitManualHex = (nextHex: string) => {
                  const clean = normalizeHexColor(nextHex);
                  if (!clean) return;
                  setManualMonetSeedHex(clean);
                  setMonetSeedHex(clean);
                  setMonetHexDraft(clean);
                  setMonetIsManual(true);
                  applyTheme(
                    config.theme,
                    activePaper,
                    currentPaperTexture,
                    "monet",
                    currentMonetTintPaper,
                  );
                  window.dispatchEvent(new CustomEvent("suji-monet-changed", { detail: clean }));
                };

                return (
                  <div className="rounded-2xl bg-paper/55 border border-paper-deep/35 px-3.5 py-3.5 space-y-3.5">
                    {/* 顶栏：当前雅色预览珠 + 生效范围 + 壁纸/系统联动 */}
                    <div className="flex items-center justify-between gap-2">
                      <button
                        type="button"
                        onClick={() => {
                          setMonetHexDraft(monetSeedHex);
                          setMonetStudioOpen((open) => !open);
                        }}
                        className="flex items-center gap-2.5 min-w-0 text-left group cursor-pointer"
                        title="点击展开或收起自由调色台"
                      >
                        <span
                          className="w-7 h-7 rounded-full shrink-0 relative transition-transform duration-150 group-active:scale-95"
                          style={{
                            background: `radial-gradient(circle at 32% 28%, rgba(255,255,255,0.42) 0%, transparent 52%), ${monetSeedHex}`,
                            boxShadow:
                              "inset 0 1px 1.5px rgba(255,255,255,0.45), inset 0 -1.5px 3px rgba(0,0,0,0.22), 0 2px 6px rgba(0,0,0,0.12)",
                          }}
                        />
                        <span className="flex flex-col min-w-0">
                          <span className="flex items-center gap-1.5">
                            <span className="text-[12px] font-display font-medium text-ink truncate">
                              {matchedPreset
                                ? matchedPreset.name
                                : monetIsManual
                                  ? t("settings.monet.customSource", { defaultValue: "自由调色" })
                                  : capabilities.mobile
                                    ? t("settings.monet.wallpaperSource", {
                                        defaultValue: "壁纸取色",
                                      })
                                    : t("settings.monet.systemSource", {
                                        defaultValue: "系统强调色",
                                      })}
                            </span>
                            <span className="text-[10px] font-mono uppercase text-ink-ghost">
                              {monetSeedHex}
                            </span>
                          </span>
                          <span className="text-[10px] font-body text-ink-faint leading-tight truncate">
                            {currentMonetTintPaper
                              ? t("settings.monet.scopeTintPaper", {
                                  defaultValue: "强调色、卡片与柔和纸染已生效",
                                })
                              : t("settings.monet.scopeAccentOnly", {
                                  defaultValue: "仅渲染强调色与卡片折射，保留原纸底",
                                })}
                          </span>
                        </span>
                      </button>

                      <div className="flex items-center gap-1.5 shrink-0">
                        <button
                          type="button"
                          disabled={monetRefreshing}
                          onClick={async () => {
                            if (monetRefreshing) return;
                            setMonetRefreshing(true);
                            try {
                              const nextHex = await refreshSystemMonetSeedHex(true);
                              setMonetSeedHex(nextHex);
                              setMonetHexDraft(nextHex);
                              setMonetIsManual(false);
                              applyTheme(
                                config.theme,
                                activePaper,
                                currentPaperTexture,
                                "monet",
                                currentMonetTintPaper,
                              );
                              window.dispatchEvent(
                                new CustomEvent("suji-monet-changed", { detail: nextHex }),
                              );
                              showToast(
                                capabilities.mobile
                                  ? `已同步壁纸色 (${nextHex.toUpperCase()})`
                                  : `已同步系统强调色 (${nextHex.toUpperCase()})`,
                                "info",
                              );
                            } finally {
                              setMonetRefreshing(false);
                            }
                          }}
                          className="h-7 px-2.5 rounded-full bg-paper-warm/90 text-[10.5px] font-body text-ink-soft hover:text-bamboo transition-colors cursor-pointer disabled:opacity-50"
                        >
                          {monetRefreshing
                            ? "读取…"
                            : capabilities.mobile
                              ? t("settings.monet.syncWallpaper", { defaultValue: "壁纸" })
                              : t("settings.monet.syncSystem", { defaultValue: "系统" })}
                        </button>
                      </div>
                    </div>

                    <div className="pt-2 border-t border-paper-deep/25 space-y-1">
                      <ToggleRow
                        label={t("settings.monet.tintPaperLabel", { defaultValue: "同步微染纸面" })}
                        checked={currentMonetTintPaper}
                        onChange={(checked) => {
                          onChange({
                            ...config,
                            paperTheme: activePaper,
                            accentMode: "monet",
                            monetTintPaper: checked,
                          });
                          applyTheme(
                            config.theme,
                            activePaper,
                            currentPaperTexture,
                            "monet",
                            checked,
                          );
                          watchSystemTheme(
                            config.theme,
                            activePaper,
                            currentPaperTexture,
                            "monet",
                            checked,
                          );
                          window.dispatchEvent(
                            new CustomEvent("suji-monet-changed", { detail: monetSeedHex }),
                          );
                        }}
                      />
                      <p className="text-[10px] leading-snug text-ink-ghost px-0.5">
                        {t("settings.monet.tintPaperHint", {
                          defaultValue: "关闭仅着色强调色与卡片，开启在当前纸色上混入柔和彩韵。",
                        })}
                      </p>
                    </div>

                    {/* 画廊级无框 4×2 东方矿物雅色珠阵 */}
                    <div className="grid grid-cols-4 gap-y-3 gap-x-2 pt-0.5">
                      {DESIGNER_MONET_PRESETS.map((preset) => {
                        const activePreset =
                          monetIsManual && monetSeedHex.toLowerCase() === preset.hex.toLowerCase();
                        return (
                          <button
                            key={preset.id}
                            type="button"
                            onClick={() => commitManualHex(preset.hex)}
                            title={`${preset.name} · ${preset.subtitle} (${preset.hex.toUpperCase()})`}
                            className="flex flex-col items-center gap-1.5 py-0.5 cursor-pointer group"
                          >
                            <span
                              className={`w-8 h-8 rounded-full flex items-center justify-center transition-transform duration-150 group-active:scale-92 ${
                                activePreset ? "scale-[1.06]" : "hover:scale-[1.05]"
                              }`}
                              style={{
                                background: `radial-gradient(circle at 32% 28%, rgba(255,255,255,0.42) 0%, transparent 54%), ${preset.hex}`,
                                boxShadow: activePreset
                                  ? `0 0 0 2px var(--color-paper), 0 0 0 3.5px ${preset.hex}, inset 0 1px 1.5px rgba(255,255,255,0.42)`
                                  : "inset 0 1px 1.5px rgba(255,255,255,0.38), inset 0 -1.5px 3px rgba(0,0,0,0.22), 0 2px 5px rgba(0,0,0,0.1)",
                              }}
                            >
                              {activePreset && (
                                <svg
                                  width="12"
                                  height="12"
                                  viewBox="0 0 24 24"
                                  fill="none"
                                  stroke="#ffffff"
                                  strokeWidth="3"
                                  strokeLinecap="round"
                                  strokeLinejoin="round"
                                >
                                  <polyline points="20 6 9 17 4 12" />
                                </svg>
                              )}
                            </span>
                            <span
                              className={`text-[10.5px] font-body leading-none ${
                                activePreset
                                  ? "text-ink font-medium"
                                  : "text-ink-faint group-hover:text-ink-soft"
                              }`}
                            >
                              {preset.name}
                            </span>
                          </button>
                        );
                      })}
                    </div>

                    {/* 底部细调入口：原生自绘丝滑光谱条 */}
                    <div className="pt-2 border-t border-paper-deep/25 space-y-2.5">
                      <button
                        type="button"
                        onClick={() => {
                          setMonetHexDraft(monetSeedHex);
                          setMonetStudioOpen((open) => !open);
                        }}
                        className="w-full flex items-center justify-between text-[11px] font-body text-ink-faint hover:text-bamboo transition-colors cursor-pointer"
                      >
                        <span className="inline-flex items-center gap-1.5">
                          <span
                            className="w-3 h-3 rounded-full shrink-0"
                            style={{
                              background:
                                "conic-gradient(from 0deg, #b56a54, #a68856, #668572, #547696, #7a6d9b, #a46877, #b56a54)",
                            }}
                          />
                          <span>
                            {t("settings.monet.freeTune", {
                              defaultValue: "自由调色 · 细调色相与浓淡",
                            })}
                          </span>
                        </span>
                        <span className="text-[10px] text-ink-ghost">
                          {monetStudioOpen ? "收起 ▴" : "展开 ▾"}
                        </span>
                      </button>

                      {monetStudioOpen && (
                        <div className="space-y-3 pt-1" data-no-swipe-back="true">
                          {/* 1. 东方低饱和连续色相光谱带 */}
                          <div className="space-y-1">
                            <div className="flex items-center justify-between text-[10px] text-ink-ghost">
                              <span>色相</span>
                              <span className="font-mono tabular-nums">{currentHue}°</span>
                            </div>
                            <div
                              className="relative h-6 flex items-center"
                              data-no-swipe-back="true"
                            >
                              <div
                                className="w-full h-3 rounded-full"
                                style={{
                                  background:
                                    "linear-gradient(90deg, #a8645c 0%, #a88356 17%, #6d8c68 33%, #588a8c 50%, #5c739e 67%, #836a99 83%, #a8645c 100%)",
                                  boxShadow: "inset 0 1px 2px rgba(0,0,0,0.16)",
                                }}
                              />
                              <input
                                type="range"
                                min={0}
                                max={359}
                                step={1}
                                value={currentHue}
                                data-no-swipe-back="true"
                                aria-label="调整莫奈色相"
                                onChange={(e) => {
                                  const h = Number(e.target.value);
                                  const nextS = Math.max(currentChroma, 24);
                                  commitManualHex(hslToHex(h, nextS, 48));
                                }}
                                className="absolute inset-0 w-full h-full opacity-0 cursor-pointer"
                              />
                              <span
                                className="pointer-events-none absolute top-1/2 -translate-y-1/2 -translate-x-1/2 w-5 h-5 rounded-full border-2 border-white shadow-[0_2px_6px_rgba(0,0,0,0.28)]"
                                style={{
                                  left: `${(currentHue / 359) * 100}%`,
                                  backgroundColor: hslToHex(
                                    currentHue,
                                    Math.max(currentChroma, 28),
                                    48,
                                  ),
                                }}
                              />
                            </div>
                          </div>

                          {/* 2. 浓淡雅度条（0% 极简钛灰 → 68% 温润矿彩） */}
                          <div className="space-y-1">
                            <div className="flex items-center justify-between text-[10px] text-ink-ghost">
                              <span>浓淡（极简钛灰 ↔ 矿物彩度）</span>
                              <span className="font-mono tabular-nums">{currentChroma}%</span>
                            </div>
                            <div
                              className="relative h-6 flex items-center"
                              data-no-swipe-back="true"
                            >
                              <div
                                className="w-full h-3 rounded-full"
                                style={{
                                  background: `linear-gradient(90deg, #6b6f75 0%, ${hslToHex(currentHue, 62, 48)} 100%)`,
                                  boxShadow: "inset 0 1px 2px rgba(0,0,0,0.16)",
                                }}
                              />
                              <input
                                type="range"
                                min={0}
                                max={68}
                                step={1}
                                value={currentChroma}
                                data-no-swipe-back="true"
                                aria-label="调整莫奈浓淡彩度"
                                onChange={(e) => {
                                  const s = Number(e.target.value);
                                  commitManualHex(hslToHex(currentHue, s, s < 6 ? 39 : 48));
                                }}
                                className="absolute inset-0 w-full h-full opacity-0 cursor-pointer"
                              />
                              <span
                                className="pointer-events-none absolute top-1/2 -translate-y-1/2 -translate-x-1/2 w-5 h-5 rounded-full border-2 border-white shadow-[0_2px_6px_rgba(0,0,0,0.28)]"
                                style={{
                                  left: `${(currentChroma / 68) * 100}%`,
                                  backgroundColor: monetSeedHex,
                                }}
                              />
                            </div>
                          </div>

                          {/* 3. 精确 Hex 色值微调 */}
                          <div className="flex items-center justify-between gap-2 pt-0.5">
                            <span className="text-[10px] text-ink-ghost">精确色值</span>
                            <input
                              type="text"
                              value={monetHexDraft}
                              maxLength={7}
                              spellCheck={false}
                              aria-label="输入十六进制色值"
                              onChange={(e) => {
                                const raw = e.target.value;
                                setMonetHexDraft(raw);
                                const valid = normalizeHexColor(raw);
                                if (valid) commitManualHex(valid);
                              }}
                              onBlur={() => setMonetHexDraft(monetSeedHex)}
                              className="w-24 h-7 px-2 rounded-lg border border-paper-deep/50 bg-paper-warm/70 text-right text-[11px] font-mono uppercase text-ink-soft focus:border-bamboo/60"
                            />
                          </div>
                        </div>
                      )}
                    </div>
                  </div>
                );
              })()}
          </div>

          <div className="space-y-1.5">
            <div className="flex items-center justify-between">
              <label className="block text-[11px] font-body text-ink-faint">
                {t("settings.paperTexture.label", { defaultValue: "宣纸肌理质感" })}
              </label>
              <span className="text-[10px] font-body text-ink-ghost">竹帘细纹 · 温润纸光</span>
            </div>
            <SlidingButtonGroup
              options={paperTextureOptions}
              value={currentPaperTexture}
              onChange={(v: PaperTexture) => {
                setConfigValue("paperTexture", v);
                applyPaperTexture(v);
              }}
            />
          </div>

          <div className="pt-1 border-t border-paper-deep/25 space-y-1">
            <ToggleRow
              label={t("settings.liquidGlassCards.label", {
                defaultValue: "液态玻璃卡片（Liquid Glass）",
              })}
              checked={Boolean(config.liquidGlassCards)}
              onChange={(checked) => {
                setConfigValue("liquidGlassCards", checked);
                applyLiquidGlassCards(checked);
              }}
            />
            <p className="text-[10px] leading-snug text-ink-ghost px-0.5">
              开启后瀑布流与卡片呈半透明毛玻璃折射光泽，关闭即恢复高对比素纸卡片。
            </p>
          </div>

          {capabilities.desktopFeatures && (
            <div className="space-y-1.5">
              <div className="flex items-center justify-between">
                <label className="block text-[11px] font-body text-ink-faint">
                  {t("settings.readingWidth.label", { defaultValue: "正文阅读版心" })}
                </label>
                <span className="text-[10px] font-body text-ink-ghost">也可在底栏一键切换</span>
              </div>
              <SlidingButtonGroup
                options={[
                  {
                    value: "comfortable" as ReadingWidth,
                    label: t("settings.readingWidth.comfortable", { defaultValue: "黄金版心" }),
                  },
                  {
                    value: "full" as ReadingWidth,
                    label: t("settings.readingWidth.full", { defaultValue: "铺满窗口" }),
                  },
                ]}
                value={(config.readingWidth ?? "comfortable") as ReadingWidth}
                onChange={(v: ReadingWidth) => setConfigValue("readingWidth", v)}
              />
            </div>
          )}

          {capabilities.desktopFeatures && (
            <div className="rounded-xl border border-paper-deep/35 bg-paper/55 overflow-hidden">
              <button
                type="button"
                onClick={() => setWallpaperExpanded((prev) => !prev)}
                className="w-full flex items-center justify-between px-3 h-9 text-left hover:bg-paper-warm/50 transition-colors cursor-pointer"
              >
                <div className="flex items-center gap-2 min-w-0">
                  <span className="text-[11.5px] font-body text-ink-soft">
                    {t("settings.background.label", { defaultValue: "自定义背景图片" })}
                  </span>
                  <span
                    className={`text-[10px] px-1.5 py-0.5 rounded-md ${
                      hasCustomWallpaper
                        ? "bg-bamboo-mist text-bamboo font-medium"
                        : "bg-paper-warm text-ink-ghost"
                    }`}
                  >
                    {hasCustomWallpaper ? "已设置" : "默认宣纸"}
                  </span>
                </div>
                <svg
                  width="12"
                  height="12"
                  viewBox="0 0 12 12"
                  fill="none"
                  stroke="currentColor"
                  strokeWidth="1.5"
                  strokeLinecap="round"
                  strokeLinejoin="round"
                  className={`text-ink-ghost transition-transform duration-200 ${
                    wallpaperExpanded ? "rotate-180" : ""
                  }`}
                >
                  <path d="M2.5 4.5L6 8l3.5-3.5" />
                </svg>
              </button>
              {wallpaperExpanded && (
                <div className="px-3 pb-3 pt-1.5 border-t border-paper-deep/25 space-y-2">
                  <div className="flex gap-1.5">
                    <input
                      type="text"
                      value={
                        (config.backgroundImagePath &&
                          (localStorage.getItem("backgroundImageName") ||
                            config.backgroundImagePath.split(/[/\\]/).pop())) ||
                        t("settings.background.default", { defaultValue: "默认背景" })
                      }
                      readOnly
                      className="min-w-0 flex-1 h-8 px-2.5 rounded-lg bg-paper-warm/70 border border-paper-deep/40 text-[11px] font-mono text-ink-faint truncate"
                    />
                    <button
                      type="button"
                      onClick={() => {
                        void chooseBackgroundImage().then(async (path) => {
                          if (!path) return;
                          const originalName = path.split(/[/\\]/).pop() ?? "";
                          const saved = await invoke<string>("copy_background_image", {
                            sourcePath: path,
                          });
                          localStorage.setItem("backgroundImageName", originalName);
                          setConfigValue("backgroundImagePath", saved);
                        });
                      }}
                      className="h-8 px-2.5 rounded-lg border border-paper-deep/45 text-[11px] text-ink-faint hover:text-bamboo hover:bg-bamboo-mist/50 transition-colors cursor-pointer shrink-0"
                    >
                      {t("settings.background.choose", { defaultValue: "选择" })}
                    </button>
                    {config.backgroundImagePath && (
                      <button
                        type="button"
                        onClick={() => {
                          localStorage.removeItem("backgroundImageName");
                          setConfigValue("backgroundImagePath", "");
                        }}
                        className="h-8 px-2.5 rounded-lg border border-red-400/40 text-[11px] text-red-400 hover:bg-red-400/10 transition-colors cursor-pointer shrink-0"
                      >
                        {t("settings.background.clear", { defaultValue: "清除" })}
                      </button>
                    )}
                  </div>
                  <SlidingButtonGroup
                    options={backgroundFits}
                    value={config.backgroundFit ?? "cover"}
                    onChange={(value: BackgroundFit) => setConfigValue("backgroundFit", value)}
                  />
                  <RangeRow
                    label={t("settings.background.dim", { defaultValue: "遮罩" })}
                    value={config.backgroundDim ?? 0.25}
                    min={0}
                    max={1}
                    step={0.01}
                    format={(value) => `${Math.round(value * 100)}%`}
                    onChange={(value) => setConfigValue("backgroundDim", value)}
                  />
                  <RangeRow
                    label={t("settings.background.scale", { defaultValue: "缩放" })}
                    value={config.backgroundScale ?? 1}
                    min={0.5}
                    max={2}
                    step={0.05}
                    format={(value) => `${Math.round(value * 100)}%`}
                    onChange={(value) => setConfigValue("backgroundScale", value)}
                  />
                  <RangeRow
                    label={t("settings.background.positionX", { defaultValue: "横向" })}
                    value={config.backgroundPositionX ?? 50}
                    min={0}
                    max={100}
                    step={1}
                    format={(value) => `${value}%`}
                    onChange={(value) => setConfigValue("backgroundPositionX", value)}
                  />
                  <RangeRow
                    label={t("settings.background.positionY", { defaultValue: "纵向" })}
                    value={config.backgroundPositionY ?? 50}
                    min={0}
                    max={100}
                    step={1}
                    format={(value) => `${value}%`}
                    onChange={(value) => setConfigValue("backgroundPositionY", value)}
                  />
                  <RangeRow
                    label={t("settings.background.blur", { defaultValue: "模糊" })}
                    value={config.backgroundBlur ?? 0}
                    min={0}
                    max={20}
                    step={1}
                    format={(value) => `${value}px`}
                    onChange={(value) => setConfigValue("backgroundBlur", value)}
                  />
                </div>
              )}
            </div>
          )}

          <div className="space-y-1.5">
            <label className="block text-[11px] font-body text-ink-faint">
              {t("settings.locale.label", { defaultValue: "界面语言" })}
            </label>
            <SlidingButtonGroup
              options={localeOptions}
              value={config.locale}
              onChange={(value) => setConfigValue("locale", value)}
            />
          </div>
        </section>

        {/* 二、写作与阅读 */}
        <section className="floral-apple-card rounded-2xl p-3.5 space-y-2.5">
          <SectionHeader title="写作与阅读" subtitle="默认类型、字号与编辑体验" />

          <div className="space-y-1.5">
            <div className="flex items-center justify-between">
              <label className="block text-[11px] font-body text-ink-faint">
                {t("settings.defaultNoteKind.label", { defaultValue: "默认新建笔记类型" })}
              </label>
              <span className="text-[10px] font-body text-ink-ghost">点「+ 新建」默认使用</span>
            </div>
            <SlidingButtonGroup
              options={defaultNoteKindOptions}
              value={config.defaultNoteKind === "plain" ? "plain" : "markdown"}
              onChange={(v: DefaultNoteKind) => setConfigValue("defaultNoteKind", v)}
            />
          </div>

          <div className="space-y-1.5">
            <label className="block text-[11px] font-body text-ink-faint">
              {t("settings.defaultView.label", { defaultValue: "Markdown 默认视图" })}
            </label>
            <SlidingButtonGroup
              options={viewModes}
              value={
                capabilities.mobile && config.defaultViewMode === "split"
                  ? "preview"
                  : config.defaultViewMode
              }
              onChange={(v) => setConfigValue("defaultViewMode", v)}
            />
          </div>

          <div className="space-y-1.5">
            <label className="block text-[11px] font-body text-ink-faint">
              {t("settings.fontChoice.label", { defaultValue: "正文与界面字体" })}
            </label>
            <SlidingButtonGroup
              options={fontChoiceOptions}
              value={activeFontChoice}
              buttonClassName="h-7 flex-1 min-w-0 text-[11px] px-1.5 whitespace-nowrap"
              onChange={(next) => {
                applyFontConfig(next, customFontDraft);
                onChange({ ...config, fontChoice: next });
              }}
            />
            {activeFontChoice === "custom" && (
              <div className="space-y-2 rounded-xl border border-paper-deep/35 bg-paper/55 p-2.5 mt-1.5">
                <div className="flex items-center gap-1.5">
                  <input
                    type="text"
                    value={customFontDraft}
                    onChange={(event) => {
                      const next = event.target.value;
                      setCustomFontDraft(next);
                      applyFontConfig("custom", next);
                    }}
                    onBlur={() => {
                      const trimmed = customFontDraft.trim();
                      if (trimmed !== (config.customFontFamily ?? "")) {
                        onChange({ ...config, fontChoice: "custom", customFontFamily: trimmed });
                      }
                    }}
                    onKeyDown={(event) => {
                      if (event.key === "Enter") {
                        event.currentTarget.blur();
                      }
                    }}
                    placeholder={t("settings.fontChoice.customPlaceholder", {
                      defaultValue: "输入或筛选本机字体名（支持逗号回退栈）",
                    })}
                    className="min-w-0 flex-1 h-7 px-2 rounded-lg bg-cloud/85 border border-paper-deep/45 text-[11px] text-ink outline-none focus:border-bamboo/60"
                  />
                  {customFontDraft && (
                    <button
                      type="button"
                      onClick={() => {
                        setCustomFontDraft("");
                        applyFontConfig("custom", "");
                      }}
                      className="h-7 px-2 rounded-lg border border-paper-deep/40 text-[10.5px] text-ink-ghost hover:text-ink-soft cursor-pointer shrink-0"
                      title="清空"
                    >
                      ×
                    </button>
                  )}
                  <button
                    type="button"
                    onClick={() => {
                      setCustomFontDraft("");
                      applyFontConfig("harmony", "");
                      onChange({ ...config, fontChoice: "harmony", customFontFamily: "" });
                    }}
                    className="h-7 px-2 rounded-lg border border-paper-deep/45 text-[10.5px] text-ink-faint hover:text-bamboo hover:border-bamboo/45 cursor-pointer shrink-0 whitespace-nowrap"
                  >
                    {t("settings.fontChoice.reset", { defaultValue: "恢复默认" })}
                  </button>
                </div>

                <div
                  className="rounded-lg bg-paper-warm/55 border border-paper-deep/25 px-2.5 py-1.5 text-[12px] text-ink-soft truncate"
                  style={{ fontFamily: resolveFontStack("custom", customFontDraft) ?? undefined }}
                >
                  {t("settings.fontChoice.previewSample", {
                    defaultValue: "素记 Suji · 山海皆可平 123456",
                  })}
                </div>

                {capabilities.desktopFeatures && (
                  <div className="max-h-32 overflow-y-auto scrollbar-hidden rounded-lg border border-paper-deep/30 bg-cloud/65 divide-y divide-paper-deep/20">
                    {systemFontsLoading ? (
                      <div className="px-2.5 py-2 text-[10.5px] text-ink-ghost">
                        {t("settings.fontChoice.loadingFonts", {
                          defaultValue: "正在读取本机字体…",
                        })}
                      </div>
                    ) : filteredSystemFonts.length === 0 ? (
                      <div className="px-2.5 py-2 text-[10.5px] text-ink-ghost">
                        {t("settings.fontChoice.systemFontsEmpty", {
                          defaultValue: "未找到匹配的本机字体，可直接输入字体名后回车应用",
                        })}
                      </div>
                    ) : (
                      filteredSystemFonts.map((fontName) => {
                        const selected =
                          customFontDraft.trim().toLowerCase() === fontName.toLowerCase();
                        return (
                          <button
                            key={fontName}
                            type="button"
                            onClick={() => {
                              setCustomFontDraft(fontName);
                              applyFontConfig("custom", fontName);
                              onChange({
                                ...config,
                                fontChoice: "custom",
                                customFontFamily: fontName,
                              });
                            }}
                            className={`w-full text-left px-2.5 py-1 text-[11px] flex items-center justify-between gap-2 transition-colors cursor-pointer ${
                              selected
                                ? "bg-bamboo-mist/85 text-bamboo font-medium"
                                : "text-ink-soft hover:bg-paper-warm/70"
                            }`}
                            style={{ fontFamily: `"${fontName}", sans-serif` }}
                          >
                            <span className="truncate">{fontName}</span>
                            {selected && <span className="text-[10px] shrink-0">✓</span>}
                          </button>
                        );
                      })
                    )}
                  </div>
                )}

                <p className="text-[10px] leading-relaxed text-ink-ghost">
                  {t("settings.fontChoice.customHint", {
                    defaultValue: "作用于主窗口、置顶便签与阅读区（保留代码块等宽字体）。",
                  })}
                </p>
              </div>
            )}
          </div>

          <RangeRow
            label={t("settings.fontSize.editor", { defaultValue: "正文字号" })}
            value={config.fontSize ?? 14}
            min={8}
            max={30}
            step={1}
            format={(v) => `${v}px`}
            onChange={(v) => setConfigValue("fontSize", v)}
          />

          <RangeRow
            label={t("settings.tabIndentSize", { defaultValue: "Tab 缩进" })}
            value={config.tabIndentSize ?? 2}
            min={1}
            max={8}
            step={1}
            format={(v) => `${v} 格`}
            onChange={(v) => setConfigValue("tabIndentSize", v)}
          />

          <div className="space-y-1.5 pt-0.5">
            <ToggleRow
              label={t("settings.autoSave.note", { defaultValue: "自动保存笔记" })}
              checked={config.noteAutoSave}
              onChange={(checked) => setConfigValue("noteAutoSave", checked)}
            />
            <ToggleRow
              label={t("settings.renderHtmlMarkdown", { defaultValue: "允许 HTML 标签渲染" })}
              checked={config.renderHtmlMarkdown}
              onChange={(checked) => setConfigValue("renderHtmlMarkdown", checked)}
            />
            {capabilities.desktopFeatures && (
              <ToggleRow
                label={t("settings.splitScrollSync", { defaultValue: "分栏同步滚动" })}
                checked={config.splitScrollSync ?? true}
                onChange={(checked) => setConfigValue("splitScrollSync", checked)}
              />
            )}
          </div>
        </section>

        {/* 三、桌面便签、磁贴与快捷键（仅 Windows 桌面端） */}
        {capabilities.desktopFeatures && (
          <section className="floral-apple-card rounded-2xl p-3.5 space-y-2.5">
            <SectionHeader title="桌面窗口、磁贴与快捷键" subtitle="全局呼出、托盘驻留与置顶便签" />

            <div className="space-y-2">
              <div className="space-y-1">
                <label className="block text-[11px] font-body text-ink-faint px-0.5">
                  {t("settings.quickNoteShortcut", { defaultValue: "快捷记录全局快捷键" })}
                </label>
                <ShortcutRecorder
                  value={config.globalShortcut}
                  onChange={(v) => setConfigValue("globalShortcut", v)}
                />
              </div>
              <div className="space-y-1">
                <label className="block text-[11px] font-body text-ink-faint px-0.5">
                  {t("settings.visibilityShortcut", { defaultValue: "显示/隐藏主窗快捷键" })}
                </label>
                <ShortcutRecorder
                  value={config.toggleVisibilityShortcut}
                  onChange={(v) => setConfigValue("toggleVisibilityShortcut", v)}
                />
              </div>
            </div>

            <div className="space-y-1.5">
              <ToggleRow
                label={t("settings.closeToTray", { defaultValue: "关闭主窗时最小化到托盘" })}
                checked={config.closeToTray}
                onChange={(checked) => setConfigValue("closeToTray", checked)}
              />
              <ToggleRow
                label={t("settings.autostart", { defaultValue: "开机自启" })}
                checked={config.autostart}
                onChange={(checked) => setConfigValue("autostart", checked)}
              />
              <ToggleRow
                label={t("settings.openAtCursor", { defaultValue: "快捷键呼出时跟随鼠标位置" })}
                checked={config.openAtCursor ?? true}
                onChange={(checked) => setConfigValue("openAtCursor", checked)}
              />
            </div>

            <div className="rounded-xl border border-paper-deep/35 bg-paper/55 overflow-hidden">
              <button
                type="button"
                onClick={() => setTileSettingsExpanded((prev) => !prev)}
                className="w-full flex items-center justify-between px-3 h-9 text-left hover:bg-paper-warm/50 transition-colors cursor-pointer"
              >
                <div className="flex items-center gap-2 min-w-0">
                  <span className="text-[11.5px] font-body text-ink-soft">
                    小窗便签与桌面磁贴设置
                  </span>
                  <span className="text-[10px] font-mono px-1.5 py-0.5 rounded-md bg-paper-warm text-ink-ghost tabular-nums">
                    {config.surfaceFontSize ?? 14}px
                  </span>
                </div>
                <svg
                  width="12"
                  height="12"
                  viewBox="0 0 12 12"
                  fill="none"
                  stroke="currentColor"
                  strokeWidth="1.5"
                  strokeLinecap="round"
                  strokeLinejoin="round"
                  className={`text-ink-ghost transition-transform duration-200 ${
                    tileSettingsExpanded ? "rotate-180" : ""
                  }`}
                >
                  <path d="M2.5 4.5L6 8l3.5-3.5" />
                </svg>
              </button>
              {tileSettingsExpanded && (
                <div className="px-3 pb-3 pt-2 border-t border-paper-deep/25 space-y-2">
                  <RangeRow
                    label={t("settings.fontSize.surface", { defaultValue: "磁贴字号" })}
                    value={config.surfaceFontSize ?? 14}
                    min={8}
                    max={30}
                    step={1}
                    format={(v) => `${v}px`}
                    onChange={(v) => setConfigValue("surfaceFontSize", v)}
                  />

                  <div className="space-y-1.5">
                    <label className="block text-[11px] font-body text-ink-faint">
                      {t("settings.tileColor.label", { defaultValue: "磁贴底色" })}
                    </label>
                    <SlidingButtonGroup
                      options={tileColorModes}
                      value={config.tileColorMode}
                      onChange={(v: TileColorMode) => setConfigValue("tileColorMode", v)}
                    />
                    {config.tileColorMode === "custom" && (
                      <div className="flex items-center gap-2">
                        <input
                          type="color"
                          value={normalizeTileColor(config.tileColor)}
                          onChange={(event) => setConfigValue("tileColor", event.target.value)}
                          className="w-10 h-8 rounded-lg border border-paper-deep/40 bg-paper-warm/70 cursor-pointer"
                        />
                        <input
                          type="text"
                          value={config.tileColor}
                          onChange={(event) => setConfigValue("tileColor", event.target.value)}
                          placeholder="#f6f3ec"
                          spellCheck={false}
                          className="min-w-0 flex-1 h-8 px-2.5 rounded-lg bg-paper-warm/70 border border-paper-deep/40 text-[12px] font-mono text-ink-soft outline-none"
                        />
                        <button
                          type="button"
                          onClick={() => setConfigValue("tileColor", DEFAULT_TILE_COLOR)}
                          className="h-8 px-2.5 rounded-lg border border-paper-deep/45 text-[11px] text-ink-faint hover:text-bamboo hover:bg-bamboo-mist/50 transition-colors cursor-pointer whitespace-nowrap"
                        >
                          {t("common.default", { defaultValue: "默认" })}
                        </button>
                      </div>
                    )}
                  </div>

                  <div className="space-y-1.5 pt-0.5">
                    <ToggleRow
                      label={t("settings.autoSave.surface", { defaultValue: "小窗笔记自动保存" })}
                      checked={config.noteSurfaceAutoSave}
                      onChange={(checked) => setConfigValue("noteSurfaceAutoSave", checked)}
                    />
                    <ToggleRow
                      label={t("settings.autoSave.externalFile", {
                        defaultValue: "外部文件自动保存",
                      })}
                      checked={config.externalFileAutoSave}
                      onChange={(checked) => setConfigValue("externalFileAutoSave", checked)}
                    />
                    <ToggleRow
                      label={t("settings.rememberSurfaceSize", { defaultValue: "记住小窗尺寸" })}
                      checked={config.rememberSurfaceSize}
                      onChange={(checked) => setConfigValue("rememberSurfaceSize", checked)}
                    />
                    <ToggleRow
                      label={t("settings.tileRenderMarkdown", {
                        defaultValue: "磁贴渲染 Markdown",
                      })}
                      checked={config.tileRenderMarkdown}
                      onChange={(checked) => setConfigValue("tileRenderMarkdown", checked)}
                    />
                    <ToggleRow
                      label={t("settings.tileDoubleClickToEdit", {
                        defaultValue: "双击磁贴进入编辑",
                      })}
                      checked={config.tileDoubleClickToEdit ?? false}
                      onChange={(checked) => setConfigValue("tileDoubleClickToEdit", checked)}
                    />
                    <ToggleRow
                      label={t("settings.tileSaveReturnsToPin", { defaultValue: "保存后回到磁贴" })}
                      checked={config.tileSaveReturnsToPin ?? false}
                      onChange={(checked) => setConfigValue("tileSaveReturnsToPin", checked)}
                    />
                    <ToggleRow
                      label={t("settings.tileCtrlClose", { defaultValue: "Ctrl+右键快速关闭磁贴" })}
                      checked={config.tileCtrlClose}
                      onChange={(checked) => setConfigValue("tileCtrlClose", checked)}
                    />
                  </div>
                </div>
              )}
            </div>
          </section>
        )}

        {/* 四、悬浮速记（仅 Android 移动端） */}
        {capabilities.mobile && isFloatingBubbleSupported() && (
          <section className="floral-apple-card rounded-2xl p-3.5 space-y-2.5">
            <SectionHeader title="悬浮速记与快捷截屏" subtitle="随记随开，免弹窗截屏插图" />
            <ToggleRow
              label="速记悬浮球（随记随开随走）"
              checked={floatingEnabled}
              onChange={(checked) => {
                const next = setFloatingBubbleEnabled(checked);
                setFloatingEnabled(next);
                setFloatingPermGranted(hasFloatingBubblePermission());
              }}
            />
            <p className="text-[10.5px] leading-relaxed text-ink-ghost px-0.5">
              {floatingEnabled
                ? "已开启：悬浮窗支持右下角拖拽调大小、自由拖动、选图/贴图/录音与无弹窗截屏速记。"
                : floatingPermGranted
                  ? "开启后可在任意应用上层常驻悬浮球，随时呼出可调大小的悬浮笔记窗。"
                  : "首次开启将跳转系统授予「显示在其他应用上层」权限，授权返回后自动启用。"}
            </p>
            <div className="pt-2 border-t border-paper-deep/25 flex items-center justify-between gap-2">
              <div className="min-w-0">
                <div className="text-[11.5px] font-medium text-ink-soft">
                  无弹窗快捷截屏（Android 11+ 推荐）
                </div>
                <p className="text-[10px] leading-snug text-ink-ghost mt-0.5">
                  {quickShotState === "ready"
                    ? "已授权无障碍截屏服务：点「截屏插图」直接出图、零弹窗、不黑屏。"
                    : quickShotState === "stalled"
                      ? "系统开关已开但被系统休眠暂停：点右侧关闭再重开一次即可恢复（建议把素记电池设为「不受限制」）。"
                      : "开启「素记快捷截屏」一次授权永久免弹窗不黑屏（三星若提示受限设置：应用信息右上角 ⋮ → 允许受限设置）。"}
                </p>
              </div>
              <button
                type="button"
                onClick={() => openQuickScreenshotSettings()}
                className={`h-7 px-2.5 rounded-lg text-[10.5px] font-medium shrink-0 whitespace-nowrap cursor-pointer transition-all ${
                  quickShotState === "ready"
                    ? "bg-bamboo-mist text-bamboo"
                    : quickShotState === "stalled"
                      ? "bg-amber-500/15 text-amber-600 border border-amber-500/35"
                      : "bg-bamboo text-cloud"
                }`}
              >
                {quickShotState === "ready"
                  ? "已就绪 ✓"
                  : quickShotState === "stalled"
                    ? "去重连"
                    : "去开启"}
              </button>
            </div>
            <div className="pt-2 border-t border-paper-deep/25 flex items-center justify-between gap-2">
              <div className="min-w-0">
                <div className="text-[11.5px] font-medium text-ink-soft">
                  防后台杀进程（电池不受限制）
                </div>
                <p className="text-[10px] leading-snug text-ink-ghost mt-0.5">
                  {batteryUnrestricted
                    ? "已关闭电池优化：悬浮球与无弹窗快捷截屏后台更稳定，不易掉线。"
                    : "国产/三星 ROM 会定时休眠后台导致无障碍截屏掉落，建议设为「不限制」并锁定最近任务。"}
                </p>
              </div>
              <button
                type="button"
                onClick={() => openBatteryOptimizationSettings()}
                className={`h-7 px-2.5 rounded-lg text-[10.5px] font-medium shrink-0 whitespace-nowrap cursor-pointer transition-all ${
                  batteryUnrestricted
                    ? "bg-bamboo-mist text-bamboo"
                    : "border border-bamboo/45 text-bamboo hover:bg-bamboo-mist/50"
                }`}
              >
                {batteryUnrestricted ? "已放行 ✓" : "去设置"}
              </button>
            </div>
          </section>
        )}

        {/* 五、私密防窥与暗匣 */}
        <section className="floral-apple-card rounded-2xl p-3.5 space-y-2.5">
          <SectionHeader
            title="私密防窥与暗匣"
            subtitle="列表防窥遮罩 + 暗匣隐身锁 · 跨端自动同步隐私态"
          />
          <ToggleRow
            label="在顶栏显示暗匣快捷图标"
            checked={Boolean(config.showVaultTopbarButton)}
            onChange={(checked) => setConfigValue("showVaultTopbarButton", checked)}
          />
          <p className="text-[10.5px] leading-relaxed text-ink-ghost px-0.5">
            {capabilities.mobile
              ? "默认隐藏保持极简无痕：可在瀑布流顶部深拉越界，或长按左上角「素记」图标呼出指纹 / PIN 暗匣。"
              : "默认隐藏保持极简无痕：可双击左上角「素记」图标，或按 Ctrl+Shift+L 呼出 PIN 暗匣。"}
          </p>
          <div className="pt-2 border-t border-paper-deep/25 flex items-center justify-between gap-2">
            <div className="min-w-0">
              <div className="text-[11.5px] font-medium text-ink-soft">
                暗匣安全锁（当前已收纳 {vaultCount} 篇）
              </div>
              <p className="text-[10px] leading-snug text-ink-ghost mt-0.5">
                {config.vaultPinHash
                  ? capabilities.mobile
                    ? "已设独立 PIN 码，手机端支持指纹 / 面容一键解锁，切后台自动落锁并防截屏。"
                    : "已设独立 PIN 码，开启暗匣需验证 PIN 码。"
                  : "尚未设置 PIN 码；首次开启暗匣或移入私密笔记时会引导设置 4–6 位数字 PIN。"}
              </p>
            </div>
            <div className="flex items-center gap-1.5 shrink-0">
              {onRequestSetupOrChangePin && (
                <button
                  type="button"
                  onClick={() => onRequestSetupOrChangePin()}
                  className="h-7 px-2.5 rounded-lg border border-paper-deep/60 text-[10.5px] text-ink-soft hover:text-bamboo hover:border-bamboo/40 cursor-pointer transition-colors"
                >
                  {config.vaultPinHash ? "修改 PIN" : "设置 PIN"}
                </button>
              )}
              {onRequestOpenVault && (
                <button
                  type="button"
                  onClick={() => {
                    onClose();
                    onRequestOpenVault();
                  }}
                  className="h-7 px-2.5 rounded-lg bg-bamboo text-cloud text-[10.5px] font-medium hover:bg-bamboo-light cursor-pointer transition-colors"
                >
                  开启暗匣
                </button>
              )}
            </div>
          </div>
        </section>

        {/* 本地 MCP Server（仅桌面端展示） */}
        {capabilities.desktopFeatures && (
          <McpSettingsSection
            active={active}
            categories={categories}
            onOpenNoteHistory={onOpenNoteHistory}
          />
        )}

        {/* 六、同步、备份与存储 */}
        <section className="floral-apple-card rounded-2xl p-3.5 space-y-3">
          <SectionHeader title="同步、备份与存储" subtitle="纯本地文件管理 · 局域网端到端加密" />

          <SyncSettingsSection active={active} />

          <div className="space-y-2 rounded-xl border border-paper-deep/35 bg-paper/60 p-3">
            <div className="flex items-center justify-between gap-2">
              <div className="min-w-0">
                <h3 className="text-[12px] font-medium text-ink-soft">
                  {t("settings.backup.title", { defaultValue: "一键全量 ZIP 备份" })}
                </h3>
                <p className="text-[10px] leading-relaxed text-ink-ghost mt-0.5">
                  {capabilities.mobile
                    ? "打包全部笔记、标签、图片、录音与分类为标准 ZIP，并调起系统保存/分享。"
                    : "打包全部笔记、标签、图片、录音与分类导出为标准 ZIP，随时留档或迁移。"}
                </p>
              </div>
              <button
                type="button"
                disabled={backupBusy}
                onClick={() => void handleExportBackup()}
                className="h-8 px-3 rounded-lg bg-bamboo text-cloud text-[11px] font-medium hover:bg-bamboo-light active:scale-[0.97] transition-all cursor-pointer disabled:opacity-50 shrink-0 whitespace-nowrap"
              >
                {backupBusy ? "打包中…" : "导出备份"}
              </button>
            </div>
            {backupMessage && (
              <p className="text-[10.5px] leading-relaxed text-bamboo break-all">{backupMessage}</p>
            )}
            {backupError && (
              <p className="text-[10.5px] leading-relaxed text-red-500 break-all">{backupError}</p>
            )}
          </div>

          <div className="space-y-2 rounded-xl border border-paper-deep/35 bg-paper/60 p-3">
            <div className="flex items-center justify-between gap-2">
              <div className="min-w-0">
                <h3 className="text-[12px] font-medium text-ink-soft">
                  {t("settings.ocr.title", { defaultValue: "图片离线识字（OCR）" })}
                </h3>
                <p className="text-[10px] leading-relaxed text-ink-ghost mt-0.5">
                  {t("settings.ocr.autoHint", {
                    defaultValue:
                      "纯本地离线识别笔记截图与插图文字，用于全文检索与局域网同步，绝不上传云端。",
                  })}
                </p>
              </div>
            </div>
            <ToggleRow
              label={t("settings.ocr.autoLabel", { defaultValue: "后台自动识别图片文字" })}
              checked={config.autoOcrEnabled ?? true}
              onChange={(checked) => setConfigValue("autoOcrEnabled", checked)}
            />
            {capabilities.desktopFeatures && ocrStatus ? (
              <div className="space-y-2 pt-0.5">
                <div className="flex flex-wrap items-center justify-between gap-2 text-[10px] leading-relaxed text-ink-ghost">
                  <span>
                    {ocrStatus.rapidOcrReady
                      ? t("settings.ocr.engineRapid", {
                          version: ocrStatus.rapidOcrModelVersion || "PP-OCRv5",
                          defaultValue: "当前引擎：RapidOCR {{version}}（ONNX 本地高精度）",
                        })
                      : t("settings.ocr.engineWinrtFallback", {
                          defaultValue:
                            "当前引擎：Windows 系统 OCR（未加载 PP-OCRv5 模型，已自动降级）",
                        })}
                  </span>
                </div>
                {ocrStatus.rapidOcrReady &&
                ((ocrStatus.legacyEngineImages ?? 0) > 0 || ocrStatus.reprocessingLegacy) ? (
                  <div className="flex flex-wrap items-center gap-2">
                    <button
                      type="button"
                      disabled={reprocessBusy || ocrStatus.reprocessingLegacy || ocrStatusBusy}
                      onClick={() => void handleReprocessLegacyOcr()}
                      className="rounded-lg border border-paper-deep/60 bg-paper px-2.5 py-1 text-[10.5px] font-medium text-ink-soft transition hover:border-ink-faint/50 hover:bg-paper-warm disabled:opacity-50"
                    >
                      {ocrStatus.reprocessingLegacy || reprocessBusy
                        ? t("settings.ocr.reprocessingLegacy", {
                            defaultValue: "正在排队使用 PP-OCRv5 重识历史图片…",
                          })
                        : t("settings.ocr.reprocessLegacy", {
                            count: ocrStatus.legacyEngineImages ?? 0,
                            defaultValue: "用高精度模型重识历史图片（{{count}} 张）",
                          })}
                    </button>
                    {reprocessError ? (
                      <span className="text-[10px] text-rose-600 dark:text-rose-400">
                        {reprocessError}
                      </span>
                    ) : null}
                  </div>
                ) : null}
                <p className="text-[10.5px] leading-relaxed text-ink-faint">
                  {ocrStatus.totalImages === 0
                    ? t("settings.ocr.statusEmpty", { defaultValue: "当前暂无需要识字的本地图片" })
                    : ocrStatus.running
                      ? ocrStatus.pendingImages > 0
                        ? t("settings.ocr.statusRunning", {
                            pending: ocrStatus.pendingImages,
                            defaultValue: `后台低优先级扫描中（待处理 ${ocrStatus.pendingImages} 张）…`,
                          })
                        : ocrStatus.reprocessingLegacy && (ocrStatus.legacyEngineImages ?? 0) > 0
                          ? t("settings.ocr.statusReprocessing", {
                              remaining: ocrStatus.legacyEngineImages ?? 0,
                              defaultValue: `正在后台重识历史图片（剩余 ${ocrStatus.legacyEngineImages ?? 0} 张）…`,
                            })
                          : t("settings.ocr.statusProgress", {
                              completed: ocrStatus.completedImages,
                              total: ocrStatus.totalImages,
                              defaultValue: `已识字 ${ocrStatus.completedImages} / ${ocrStatus.totalImages} 张图片`,
                            })
                      : ocrStatus.pendingImages === 0
                        ? `${t("settings.ocr.statusProgress", {
                            completed: ocrStatus.completedImages,
                            total: ocrStatus.totalImages,
                            defaultValue: `已识字 ${ocrStatus.completedImages} / ${ocrStatus.totalImages} 张图片`,
                          })} · ${t("settings.ocr.statusAllDone", {
                            defaultValue: "全部图片已完成离线识字",
                          })}`
                        : t("settings.ocr.statusProgress", {
                            completed: ocrStatus.completedImages,
                            total: ocrStatus.totalImages,
                            defaultValue: `已识字 ${ocrStatus.completedImages} / ${ocrStatus.totalImages} 张图片`,
                          })}
                </p>
                {ocrStatus.languagePackMissing ? (
                  <div className="rounded-lg border border-amber-500/35 bg-amber-500/10 p-2.5 space-y-2">
                    <p className="text-[11px] font-medium text-amber-700 dark:text-amber-300">
                      {t("settings.ocr.langPackMissingTitle", {
                        defaultValue: "缺少 Windows 简体中文 OCR 语言包",
                      })}
                    </p>
                    <p className="text-[10px] leading-relaxed text-ink-faint">
                      {t("settings.ocr.langPackMissingHint", {
                        defaultValue:
                          "自动后台识字已暂停。请打开 Windows 设置 → 时间和语言 → 语言和区域，为「中文（简体）」安装光学字符识别（OCR）后点击重新检测。",
                      })}
                    </p>
                    <div className="flex flex-wrap items-center gap-2">
                      <button
                        type="button"
                        onClick={() => void openUrl("ms-settings:regionlanguage")}
                        className="h-7 px-2.5 rounded-lg bg-bamboo text-cloud text-[10.5px] font-medium hover:bg-bamboo-light active:scale-[0.97] transition-all cursor-pointer"
                      >
                        {t("settings.ocr.openWindowsLangSettings", {
                          defaultValue: "打开 Windows 语言设置",
                        })}
                      </button>
                      <button
                        type="button"
                        disabled={ocrStatusBusy}
                        onClick={() => void refreshOcrStatus()}
                        className="h-7 px-2.5 rounded-lg border border-paper-deep/55 bg-cloud/80 text-ink-soft text-[10.5px] font-medium hover:text-bamboo hover:border-bamboo/45 active:scale-[0.97] transition-all cursor-pointer disabled:opacity-50"
                      >
                        {t("settings.ocr.recheck", { defaultValue: "重新检测" })}
                      </button>
                    </div>
                  </div>
                ) : null}
              </div>
            ) : null}
          </div>

          <div className="space-y-2 rounded-xl border border-paper-deep/35 bg-paper/60 p-3">
            <div className="flex items-center justify-between gap-2">
              <div className="min-w-0">
                <h3 className="text-[12px] font-medium text-ink-soft">
                  {t("settings.storage.cleanTitle", { defaultValue: "清理全库未使用图片" })}
                </h3>
                <p className="text-[10px] leading-relaxed text-ink-ghost mt-0.5">
                  {t("settings.storage.cleanDesc", {
                    defaultValue: "扫描全部活跃笔记附件目录，安全清除正文已不再引用的残留图片。",
                  })}
                </p>
              </div>
              <button
                type="button"
                disabled={cleanBusy}
                onClick={() => void handleCleanAllUnusedImages()}
                className="h-8 px-3 rounded-lg border border-paper-deep/55 bg-cloud/80 text-ink-soft text-[11px] font-medium hover:text-bamboo hover:border-bamboo/45 active:scale-[0.97] transition-all cursor-pointer disabled:opacity-50 shrink-0 whitespace-nowrap"
              >
                {cleanBusy
                  ? t("settings.storage.cleaning", { defaultValue: "扫描中…" })
                  : t("settings.storage.cleanNow", { defaultValue: "立即清理" })}
              </button>
            </div>
            {cleanMessage && (
              <p className="text-[10.5px] leading-relaxed text-bamboo break-all">{cleanMessage}</p>
            )}
            {cleanError && (
              <p className="text-[10.5px] leading-relaxed text-red-500 break-all">{cleanError}</p>
            )}
          </div>

          {capabilities.desktopFeatures && (
            <div className="space-y-1.5">
              <label className="block text-[11px] font-body text-ink-faint">
                {t("settings.dataDir", { defaultValue: "本地数据目录" })}
              </label>
              <div className="flex gap-1.5">
                <input
                  type="text"
                  value={config.dataDir}
                  readOnly
                  className="min-w-0 flex-1 h-8 px-2.5 rounded-lg bg-paper/75 border border-paper-deep/40 text-[11px] font-mono text-ink-faint truncate"
                />
                <button
                  type="button"
                  onClick={onMigrateDataDir}
                  className="h-8 px-3 rounded-lg border border-paper-deep/45 text-[11px] text-ink-faint hover:text-bamboo hover:bg-bamboo-mist/50 transition-colors cursor-pointer shrink-0"
                >
                  {t("settings.selectFolder", { defaultValue: "迁移目录" })}
                </button>
              </div>
            </div>
          )}

          {capabilities.inAppUpdates && (
            <UpdateSettingsSection mode="full" hideDownloadSource active={active} />
          )}
        </section>

        <section className="pt-1 pb-2 px-1">
          <p className="text-[10px] leading-relaxed text-ink-ghost/75">
            <span>
              {t("settings.fontNotice", {
                defaultValue:
                  "Uses HarmonyOS Sans SC font. Copyright 2021 Huawei Device Co., Ltd. Licensed under HarmonyOS Sans Fonts License Agreement.",
              })}
            </span>{" "}
            <a
              href={HARMONY_FONT_LICENSE_URL}
              target="_blank"
              rel="noreferrer"
              className="underline underline-offset-2 hover:text-ink-faint"
            >
              HarmonyOS Sans Fonts License Agreement
            </a>
          </p>
        </section>
      </div>
    </aside>
  );
});

function SectionHeader({ title, subtitle }: { title: string; subtitle: string }) {
  return (
    <div className="flex items-baseline justify-between gap-2 pb-1 border-b border-paper-deep/25">
      <div className="flex items-center gap-1.5 shrink-0">
        <span className="w-1 h-3 rounded-full bg-bamboo shrink-0" aria-hidden="true" />
        <h3 className="text-[12px] font-display font-medium text-ink whitespace-nowrap">{title}</h3>
      </div>
      <span className="text-[10px] font-body text-ink-ghost truncate min-w-0">{subtitle}</span>
    </div>
  );
}

interface ToggleRowProps {
  label: string;
  checked: boolean;
  onChange: (checked: boolean) => void;
}

function ToggleRow({ label, checked, onChange }: ToggleRowProps) {
  return (
    <label className="floral-toggle-row flex items-center justify-between h-9 rounded-lg px-2.5 bg-paper/65 border border-paper-deep/30 cursor-pointer">
      <span className="text-[12px] text-ink-soft">{label}</span>
      <input
        type="checkbox"
        checked={checked}
        onChange={(event) => onChange(event.target.checked)}
        className="sr-only"
      />
      <div
        className={`relative w-8 h-[18px] rounded-full transition-colors duration-250 ease-[cubic-bezier(0.22,1,0.36,1)] ${
          checked ? "bg-bamboo" : "bg-paper-deep/50"
        }`}
      >
        <div
          className={`absolute top-[2px] left-[2px] w-[14px] h-[14px] rounded-full bg-white shadow-[0_1px_2px_rgba(0,0,0,0.15)] transition-transform duration-250 ease-[cubic-bezier(0.22,1,0.36,1)] ${
            checked ? "translate-x-[14px]" : "translate-x-0"
          }`}
        />
      </div>
    </label>
  );
}

interface RangeRowProps {
  label: string;
  value: number;
  min: number;
  max: number;
  step: number;
  format: (value: number) => string;
  onChange: (value: number) => void;
}

function RangeRow({ label, value, min, max, step, format, onChange }: RangeRowProps) {
  return (
    <div className="flex items-center gap-2.5 h-9 rounded-lg px-2.5 bg-paper/65 border border-paper-deep/30">
      <span className="shrink-0 min-w-[44px] text-[11px] text-ink-faint whitespace-nowrap">
        {label}
      </span>
      <input
        type="range"
        min={min}
        max={max}
        step={step}
        value={value}
        onChange={(event) => onChange(Number(event.target.value))}
        className="min-w-0 flex-1 h-1 accent-bamboo cursor-pointer appearance-none bg-transparent [&::-webkit-slider-runnable-track]:h-[3px] [&::-webkit-slider-runnable-track]:rounded-full [&::-webkit-slider-runnable-track]:bg-paper-deep/50 [&::-webkit-slider-thumb]:appearance-none [&::-webkit-slider-thumb]:w-3 [&::-webkit-slider-thumb]:h-3 [&::-webkit-slider-thumb]:rounded-full [&::-webkit-slider-thumb]:bg-bamboo [&::-webkit-slider-thumb]:-mt-[4.5px] [&::-webkit-slider-thumb]:shadow-[0_1px_3px_rgba(0,0,0,0.15)]"
      />
      <span className="shrink-0 min-w-[38px] text-right text-[11px] font-mono text-ink-soft tabular-nums">
        {format(value)}
      </span>
    </div>
  );
}

interface ShortcutRecorderProps {
  value: string;
  onChange: (value: string) => void;
}

type ShortcutMsg = { key: string; params?: Record<string, string> } | { raw: string };

function ShortcutRecorder({ value, onChange }: ShortcutRecorderProps) {
  const { t } = useTranslation();
  const [checkState, setCheckState] = useState<"idle" | "checking" | "ok" | "warning" | "error">(
    "idle",
  );
  const [checkMsg, setCheckMsg] = useState<ShortcutMsg>({
    key: "settings.shortcut.forQuickNote",
  });
  const shortcutCheckRequestId = useRef(0);
  const isMounted = useRef(true);
  const platform = shortcutPlatform();

  const resolveMsg = (msg: ShortcutMsg): string =>
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    "raw" in msg ? msg.raw : (t as any)(msg.key, msg.params);

  useEffect(() => {
    isMounted.current = true;
    return () => {
      isMounted.current = false;
      shortcutCheckRequestId.current += 1;
    };
  }, []);

  const isCurrentShortcutCheck = (requestId: number) =>
    isMounted.current && requestId === shortcutCheckRequestId.current;

  const invalidateShortcutChecks = () => {
    shortcutCheckRequestId.current += 1;
  };

  const markShortcutCleared = () => {
    invalidateShortcutChecks();
    setCheckState("idle");
    setCheckMsg({ key: "settings.shortcut.cleared" });
  };

  const runShortcutCheck = async (shortcut: string, saveWhenAvailable: boolean) => {
    // 未设置是合法状态，不需要调用后端做冲突检测。
    if (!shortcut) {
      markShortcutCleared();
      return;
    }

    const requestId = shortcutCheckRequestId.current + 1;
    shortcutCheckRequestId.current = requestId;
    setCheckState("checking");
    setCheckMsg({ key: "settings.shortcut.checking" });
    try {
      const result = await checkGlobalShortcut(shortcut);
      if (!isCurrentShortcutCheck(requestId)) return;
      const conflictMsg: ShortcutMsg = {
        key: `settings.shortcut.conflict.${result.conflictType}`,
        params: { shortcut },
      };
      if (result.available) {
        setCheckState("ok");
        setCheckMsg(conflictMsg);
        if (saveWhenAvailable) {
          onChange(shortcut);
        }
      } else {
        setCheckState("warning");
        setCheckMsg(conflictMsg);
      }
    } catch (error) {
      if (!isCurrentShortcutCheck(requestId)) return;
      setCheckState("error");
      setCheckMsg(
        error instanceof Error ? { raw: error.message } : { key: "settings.shortcut.checkFailed" },
      );
    }
  };

  const recorder = useShortcutRecorder({
    onRecord: (shortcut) => {
      if (shortcut === "") {
        onChange("");
        markShortcutCleared();
      } else if (isValidGlobalShortcut(shortcut)) {
        const configString = hotkeyToConfigString(shortcut, platform);
        void runShortcutCheck(configString, true);
      } else {
        invalidateShortcutChecks();
        setCheckState("warning");
        setCheckMsg({ key: "settings.shortcut.needsModifier" });
      }
    },
  });
  const containerRef = useRef<HTMLDivElement>(null);

  const clearShortcut = () => {
    // 显式清除会保存为空值，后端据此注销旧的全局快捷键绑定。
    recorder.cancelRecording();
    onChange("");
    markShortcutCleared();
  };

  useEffect(() => {
    if (!recorder.isRecording) return;
    const handleClick = (e: MouseEvent) => {
      if (containerRef.current && !containerRef.current.contains(e.target as Node)) {
        recorder.cancelRecording();
      }
    };
    document.addEventListener("mousedown", handleClick);
    return () => document.removeEventListener("mousedown", handleClick);
  }, [recorder.isRecording, recorder.cancelRecording]);

  const liveDisplay =
    recorder.isRecording && recorder.heldKeys.length > 0
      ? formatHeldKeys(recorder.heldKeys, platform)
      : null;
  const statusClass =
    checkState === "ok"
      ? "text-bamboo"
      : checkState === "warning" || checkState === "error"
        ? "text-red-400"
        : "text-ink-ghost";
  const isChecking = checkState === "checking";

  return (
    <div ref={containerRef} className="relative space-y-1.5">
      <div className="flex gap-2">
        <button
          type="button"
          onClick={() => recorder.startRecording()}
          className={`min-w-0 flex-1 h-8 px-2.5 rounded-lg border text-[12px] flex items-center gap-2 cursor-pointer transition-colors ${
            recorder.isRecording
              ? "bg-bamboo-mist/40 border-bamboo"
              : "bg-paper/75 border-paper-deep/40 hover:border-paper-deep/60"
          }`}
        >
          {recorder.isRecording ? (
            <>
              <span className="flex-1 min-w-0 text-left text-bamboo truncate">
                {liveDisplay ||
                  t("settings.shortcut.pressHint", {
                    defaultValue: "按下快捷键；按 Delete 清空。",
                  })}
              </span>
              <span className="text-[10px] text-ink-faint shrink-0">
                {t("settings.shortcut.cancelHint", { defaultValue: "Esc 取消" })}
              </span>
            </>
          ) : (
            <>
              <span
                className={`flex-1 min-w-0 text-left truncate ${
                  value ? "text-ink-soft" : "text-ink-ghost"
                }`}
              >
                {value || t("settings.shortcut.notSet", { defaultValue: "未设置" })}
              </span>
              <span className="text-[10px] text-ink-ghost shrink-0">
                {t("settings.shortcut.clickToRecord", { defaultValue: "点击录制" })}
              </span>
            </>
          )}
        </button>
        <button
          type="button"
          disabled={!value || recorder.isRecording}
          onClick={clearShortcut}
          aria-label={t("settings.shortcut.clear", { defaultValue: "清除" })}
          title={t("settings.shortcut.clear", { defaultValue: "清除" })}
          className="w-8 h-8 rounded-lg border border-paper-deep/45 text-[15px] leading-none text-ink-faint hover:text-red-400 hover:bg-paper-warm/70 disabled:opacity-50 disabled:cursor-not-allowed transition-colors cursor-pointer"
        >
          ×
        </button>
        <button
          type="button"
          disabled={!value || isChecking || recorder.isRecording}
          onClick={() => void runShortcutCheck(value, false)}
          className="h-8 px-3 rounded-lg border border-paper-deep/45 text-[11px] text-ink-faint hover:text-bamboo hover:bg-bamboo-mist/50 disabled:opacity-50 disabled:cursor-not-allowed transition-colors cursor-pointer"
        >
          {isChecking
            ? t("settings.shortcut.checkingShort", { defaultValue: "检测中" })
            : t("settings.shortcut.check", { defaultValue: "检测" })}
        </button>
      </div>
      <p className={`min-h-4 text-[11px] ${statusClass}`}>{resolveMsg(checkMsg)}</p>
    </div>
  );
}
