import { listen } from "@tauri-apps/api/event";
import { useCallback, useEffect, useId, useMemo, useState } from "react";
import { useTranslation } from "react-i18next";
import { SlidingButtonGroup } from "../../components/SlidingButtonGroup";
import { showToast } from "../../components/Toast";
import { getErrorMessage } from "../notes/api";
import {
  DEFAULT_MCP_PORT,
  buildMcpConfigFromDraft,
  copyTextToClipboard,
  formatClientConfigJson,
  getMcpClientConfig,
  getMcpConfig,
  getMcpStatus,
  isMcpDraftDirty,
  listMcpAudit,
  maskClientConfigPreview,
  maskMcpToken,
  regenerateMcpToken,
  saveMcpConfig,
  validateMcpPort,
  type McpDraftFields,
} from "./api";
import type {
  McpAuditEntry,
  McpClientConfigBundle,
  McpClientTarget,
  McpConfig,
  McpMode,
  McpStatus,
} from "./types";

const DEFAULT_CONFIG: McpConfig = {
  enabled: false,
  mode: "readonly",
  allowMasked: false,
  defaultWriteCategory: "",
  defaultWriteTag: "AI整理",
  port: DEFAULT_MCP_PORT,
  token: "",
};

function formatAuditTime(timestampMs: number): string {
  if (!Number.isFinite(timestampMs) || timestampMs <= 0) return "--";
  const d = new Date(timestampMs);
  if (Number.isNaN(d.getTime())) return "--";
  return d.toLocaleString("zh-CN", {
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
  });
}

export interface McpSettingsSectionProps {
  active?: boolean;
  categories?: string[];
  onOpenNoteHistory?: (noteId: string, snapshotId?: string) => void;
  /** 测试注入用初始态；真实运行时由 IPC 拉取。 */
  initialConfig?: McpConfig;
  initialStatus?: McpStatus;
  initialBundle?: McpClientConfigBundle;
  initialAudit?: McpAuditEntry[];
  initialClient?: McpClientTarget;
  initialAuditExpanded?: boolean;
}

export function McpSettingsSection({
  active = true,
  categories = [],
  onOpenNoteHistory,
  initialConfig,
  initialStatus,
  initialBundle,
  initialAudit,
  initialClient = "antigravity",
  initialAuditExpanded = false,
}: McpSettingsSectionProps) {
  const { t } = useTranslation();
  const categoryListId = useId();
  const hasSeededInitial = initialConfig !== undefined;

  const [config, setConfig] = useState<McpConfig>(() => initialConfig ?? DEFAULT_CONFIG);
  const [status, setStatus] = useState<McpStatus | null>(() => initialStatus ?? null);
  const [bundle, setBundle] = useState<McpClientConfigBundle | null>(() => initialBundle ?? null);
  const [auditEntries, setAuditEntries] = useState<McpAuditEntry[]>(() => initialAudit ?? []);
  const [draft, setDraft] = useState<McpDraftFields>(() => {
    const base = initialConfig ?? DEFAULT_CONFIG;
    return {
      port: String(base.port || DEFAULT_MCP_PORT),
      defaultWriteCategory: base.defaultWriteCategory ?? "",
      defaultWriteTag: base.defaultWriteTag ?? "",
    };
  });

  const [selectedClient, setSelectedClient] = useState<McpClientTarget>(initialClient);
  const [showToken, setShowToken] = useState(false);
  const [tokenCopied, setTokenCopied] = useState(false);
  const [clientCopied, setClientCopied] = useState(false);
  const [rotateConfirm, setRotateConfirm] = useState(false);
  const [auditExpanded, setAuditExpanded] = useState(initialAuditExpanded);
  const [busy, setBusy] = useState<"" | "save" | "rotate" | "refresh" | "audit">("");
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  const syncDraftFromConfig = useCallback((next: McpConfig) => {
    setDraft({
      port: String(next.port || DEFAULT_MCP_PORT),
      defaultWriteCategory: next.defaultWriteCategory ?? "",
      defaultWriteTag: next.defaultWriteTag ?? "",
    });
  }, []);

  const refreshAll = useCallback(
    async (withAudit = false) => {
      try {
        const [cfg, st, bdl] = await Promise.all([
          getMcpConfig(),
          getMcpStatus(),
          getMcpClientConfig(),
        ]);
        setConfig(cfg);
        syncDraftFromConfig(cfg);
        setStatus(st);
        setBundle(bdl);
        if (withAudit) {
          const logs = await listMcpAudit(30);
          setAuditEntries(logs);
        }
        setErrorMsg(null);
      } catch (err) {
        setErrorMsg(getErrorMessage(err, t));
      }
    },
    [syncDraftFromConfig, t],
  );

  const refreshAuditOnly = useCallback(async () => {
    setBusy("audit");
    try {
      const logs = await listMcpAudit(30);
      setAuditEntries(logs);
    } catch (err) {
      setErrorMsg(getErrorMessage(err, t));
    } finally {
      setBusy("");
    }
  }, [t]);

  useEffect(() => {
    // 遵循 DEV_NOTES #39：离屏预热阶段不触发 IPC 与事件监听，仅当面板真正打开时激活
    if (!active || hasSeededInitial) return;
    let cancelled = false;
    void (async () => {
      try {
        const [cfg, st, bdl] = await Promise.all([
          getMcpConfig(),
          getMcpStatus(),
          getMcpClientConfig(),
        ]);
        if (cancelled) return;
        setConfig(cfg);
        syncDraftFromConfig(cfg);
        setStatus(st);
        setBundle(bdl);
        setErrorMsg(null);
      } catch (err) {
        if (!cancelled) setErrorMsg(getErrorMessage(err, t));
      }
    })();

    let unlisten: (() => void) | undefined;
    void listen("notes-changed", () => {
      if (cancelled) return;
      void listMcpAudit(30)
        .then((logs) => {
          if (!cancelled) setAuditEntries(logs);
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
  }, [active, hasSeededInitial, syncDraftFromConfig, t]);

  const commitConfig = useCallback(
    async (nextConfig: McpConfig, toastSuccess = false) => {
      setBusy("save");
      setErrorMsg(null);
      try {
        const saved = await saveMcpConfig(nextConfig);
        setConfig(saved);
        syncDraftFromConfig(saved);
        const [st, bdl] = await Promise.all([getMcpStatus(), getMcpClientConfig()]);
        setStatus(st);
        setBundle(bdl);
        if (toastSuccess) {
          showToast(t("settings.mcp.configSaved", { defaultValue: "MCP 配置已保存" }), "info");
        }
      } catch (err) {
        const msg = getErrorMessage(err, t);
        setErrorMsg(msg);
        showToast(msg, "error");
        // mcp.json 可能已落盘但端口绑定失败：补拉真实运行态确保 UI 不出现假成功/假停止
        try {
          const [cfg, st, bdl] = await Promise.all([
            getMcpConfig(),
            getMcpStatus(),
            getMcpClientConfig(),
          ]);
          setConfig(cfg);
          syncDraftFromConfig(cfg);
          setStatus(st);
          setBundle(bdl);
        } catch {
          // 忽略二次拉取错误
        }
      } finally {
        setBusy("");
      }
    },
    [syncDraftFromConfig, t],
  );

  const handleSaveDraft = useCallback(async () => {
    const built = buildMcpConfigFromDraft(config, draft);
    if (!built.ok) {
      const msg = t("settings.mcp.portInvalid", {
        defaultValue: "请输入 1024–65535 之间的有效端口号",
      });
      setErrorMsg(msg);
      showToast(msg, "error");
      return;
    }
    await commitConfig(built.config, true);
  }, [commitConfig, config, draft, t]);

  const handleToggleEnabled = useCallback(
    (enabled: boolean) => {
      const built = buildMcpConfigFromDraft(config, draft);
      const base = built.ok ? built.config : config;
      void commitConfig({ ...base, enabled });
    },
    [commitConfig, config, draft],
  );

  const handleChangeMode = useCallback(
    (mode: McpMode) => {
      const built = buildMcpConfigFromDraft(config, draft);
      const base = built.ok ? built.config : config;
      void commitConfig({ ...base, mode });
    },
    [commitConfig, config, draft],
  );

  const handleToggleAllowMasked = useCallback(
    (allowMasked: boolean) => {
      const built = buildMcpConfigFromDraft(config, draft);
      const base = built.ok ? built.config : config;
      void commitConfig({ ...base, allowMasked });
    },
    [commitConfig, config, draft],
  );

  const handleRotateToken = useCallback(async () => {
    setBusy("rotate");
    setErrorMsg(null);
    setRotateConfirm(false);
    try {
      const updated = await regenerateMcpToken();
      setConfig(updated);
      syncDraftFromConfig(updated);
      const [st, bdl] = await Promise.all([getMcpStatus(), getMcpClientConfig()]);
      setStatus(st);
      setBundle(bdl);
      showToast(
        t("settings.mcp.tokenRotated", { defaultValue: "已生成新的访问令牌并重载服务" }),
        "info",
      );
    } catch (err) {
      const msg = getErrorMessage(err, t);
      setErrorMsg(msg);
      showToast(msg, "error");
      void refreshAll(false);
    } finally {
      setBusy("");
    }
  }, [refreshAll, syncDraftFromConfig, t]);

  const handleCopyToken = useCallback(async () => {
    if (!config.token) return;
    try {
      await copyTextToClipboard(config.token);
      setTokenCopied(true);
      window.setTimeout(() => setTokenCopied(false), 1600);
    } catch (err) {
      showToast(getErrorMessage(err, t), "error");
    }
  }, [config.token, t]);

  const handleCopyClientConfig = useCallback(async () => {
    try {
      const latest = bundle ?? (await getMcpClientConfig());
      if (!bundle) setBundle(latest);
      const jsonText = formatClientConfigJson(latest, selectedClient);
      await copyTextToClipboard(jsonText);
      setClientCopied(true);
      const clientLabel =
        selectedClient === "antigravity"
          ? t("settings.mcp.clientAntigravity", { defaultValue: "Antigravity" })
          : selectedClient === "claudeDesktop"
            ? t("settings.mcp.clientClaudeDesktop", { defaultValue: "Claude Desktop" })
            : t("settings.mcp.clientCursor", { defaultValue: "Cursor" });
      showToast(
        t("settings.mcp.clientConfigCopied", {
          client: clientLabel,
          defaultValue: "已复制 {{client}} 配置 JSON",
        }),
        "info",
      );
      window.setTimeout(() => setClientCopied(false), 1600);
    } catch (err) {
      showToast(getErrorMessage(err, t), "error");
    }
  }, [bundle, selectedClient, t]);

  const handleToggleAudit = useCallback(() => {
    const next = !auditExpanded;
    setAuditExpanded(next);
    if (next && !hasSeededInitial) {
      void refreshAuditOnly();
    }
  }, [auditExpanded, hasSeededInitial, refreshAuditOnly]);

  const modeOptions = useMemo<Array<{ value: McpMode; label: string }>>(
    () => [
      {
        value: "readonly",
        label: t("settings.mcp.modeReadonly", { defaultValue: "只读（推荐）" }),
      },
      {
        value: "safe_write",
        label: t("settings.mcp.modeSafeWrite", { defaultValue: "安全写入" }),
      },
    ],
    [t],
  );

  const clientOptions = useMemo<Array<{ value: McpClientTarget; label: string }>>(
    () => [
      {
        value: "antigravity",
        label: t("settings.mcp.clientAntigravity", { defaultValue: "Antigravity" }),
      },
      {
        value: "claudeDesktop",
        label: t("settings.mcp.clientClaudeDesktop", { defaultValue: "Claude Desktop" }),
      },
      {
        value: "cursor",
        label: t("settings.mcp.clientCursor", { defaultValue: "Cursor" }),
      },
    ],
    [t],
  );

  const draftDirty = isMcpDraftDirty(config, draft);
  const portTrimmed = draft.port.trim();
  const portValid = portTrimmed === "" || validateMcpPort(Number(portTrimmed));
  const running = Boolean(status?.running);
  const lastError = status?.lastError || errorMsg;
  const activeEndpoint =
    status?.endpoint ||
    bundle?.endpoint ||
    `http://127.0.0.1:${status?.activePort ?? config.port ?? DEFAULT_MCP_PORT}/mcp`;
  const clientJson = useMemo(
    () => (bundle ? formatClientConfigJson(bundle, selectedClient) : ""),
    [bundle, selectedClient],
  );
  const clientPreviewJson = useMemo(
    () => (showToken ? clientJson : maskClientConfigPreview(clientJson, config.token)),
    [clientJson, config.token, showToken],
  );
  const portFallbackOccurred =
    Boolean(status?.running) &&
    status?.activePort != null &&
    status.activePort !== status.configuredPort;

  return (
    <section
      className="floral-apple-card rounded-2xl p-3.5 space-y-3"
      data-testid="mcp-settings-section"
    >
      {/* 卡片头 */}
      <div className="flex items-baseline justify-between gap-2 pb-1 border-b border-paper-deep/25">
        <div className="flex items-center gap-1.5 shrink-0">
          <span className="w-1 h-3 rounded-full bg-bamboo shrink-0" aria-hidden="true" />
          <h3 className="text-[12px] font-display font-medium text-ink whitespace-nowrap">
            {t("settings.mcp.title", { defaultValue: "本地 MCP Server（AI 连接）" })}
          </h3>
        </div>
        <span className="text-[10px] font-body text-ink-ghost truncate min-w-0">
          {t("settings.mcp.subtitle", { defaultValue: "仅本机 127.0.0.1 · 暗匣永远不可见" })}
        </span>
      </div>

      {/* 启用主开关 */}
      <label className="floral-toggle-row flex items-center justify-between h-9 rounded-lg px-2.5 bg-paper/65 border border-paper-deep/30 cursor-pointer">
        <span className="text-[12px] text-ink-soft">
          {t("settings.mcp.enableLabel", { defaultValue: "启用本地 MCP Server" })}
        </span>
        <input
          type="checkbox"
          checked={config.enabled}
          disabled={busy !== ""}
          onChange={(e) => handleToggleEnabled(e.target.checked)}
          className="sr-only"
        />
        <div
          className={`relative w-8 h-[18px] rounded-full transition-colors duration-250 ease-[cubic-bezier(0.22,1,0.36,1)] ${
            config.enabled ? "bg-bamboo" : "bg-paper-deep/50"
          }`}
        >
          <div
            className={`absolute top-[2px] left-[2px] w-[14px] h-[14px] rounded-full bg-white shadow-[0_1px_2px_rgba(0,0,0,0.15)] transition-transform duration-250 ease-[cubic-bezier(0.22,1,0.36,1)] ${
              config.enabled ? "translate-x-[14px]" : "translate-x-0"
            }`}
          />
        </div>
      </label>
      <p className="text-[10px] leading-relaxed text-ink-ghost px-0.5">
        {t("settings.mcp.enableHint", {
          defaultValue:
            "开启后供 Antigravity、Claude Desktop、Cursor 等本地 AI 工具检索与安全整理笔记。",
        })}
      </p>

      {/* 运行状态与端点 */}
      <div className="rounded-xl border border-paper-deep/35 bg-paper/60 p-2.5 space-y-2">
        <div className="flex items-center justify-between gap-2">
          <div className="flex items-center gap-1.5 min-w-0">
            <span
              className={`w-2 h-2 rounded-full shrink-0 ${
                lastError && config.enabled
                  ? "bg-red-500"
                  : running
                    ? "bg-emerald-500"
                    : config.enabled
                      ? "bg-amber-500"
                      : "bg-ink-ghost/40"
              }`}
              aria-hidden="true"
            />
            <span className="text-[11px] font-medium text-ink-soft truncate">
              {lastError && config.enabled
                ? t("settings.mcp.statusError", { defaultValue: "启动异常" })
                : running
                  ? t("settings.mcp.statusRunning", { defaultValue: "运行中" })
                  : config.enabled
                    ? t("settings.mcp.statusStarting", { defaultValue: "配置已启用（等待监听）" })
                    : t("settings.mcp.statusStopped", { defaultValue: "已停止" })}
            </span>
            {status && (
              <span
                title={status.mcpBinaryPath}
                className={`inline-flex items-center leading-none px-1.5 py-[3px] rounded text-[9.5px] font-body shrink-0 ${
                  status.mcpBinaryExists
                    ? "bg-bamboo-mist/75 text-bamboo"
                    : "bg-amber-500/12 text-amber-600 dark:text-amber-300"
                }`}
              >
                {status.mcpBinaryExists
                  ? t("settings.mcp.binaryReady", { defaultValue: "suji-mcp.exe 已就绪" })
                  : t("settings.mcp.binaryMissing", { defaultValue: "未找到 suji-mcp.exe" })}
              </span>
            )}
          </div>
          <button
            type="button"
            disabled={busy !== ""}
            onClick={() => {
              setBusy("refresh");
              void refreshAll(auditExpanded).finally(() => setBusy(""));
            }}
            className="h-6 px-2 rounded-md border border-paper-deep/45 text-[10px] text-ink-faint hover:text-bamboo hover:border-bamboo/45 cursor-pointer disabled:opacity-50 shrink-0"
          >
            {t("settings.mcp.refreshStatus", { defaultValue: "刷新状态" })}
          </button>
        </div>

        <div className="flex items-center justify-between gap-2 text-[10px]">
          <span className="text-ink-faint shrink-0">
            {t("settings.mcp.endpointLabel", { defaultValue: "本地端点" })}
          </span>
          <code className="font-mono text-ink-soft truncate select-all" title={activeEndpoint}>
            {activeEndpoint}
          </code>
        </div>

        {portFallbackOccurred && status?.activePort != null && (
          <p className="text-[10px] leading-snug text-amber-600 dark:text-amber-300">
            {t("settings.mcp.portFallbackHint", {
              configured: status.configuredPort,
              active: status.activePort,
              defaultValue: `配置端口 ${status.configuredPort} 已被占用，已自动顺延监听 ${status.activePort}`,
            })}
          </p>
        )}

        {status && !status.mcpBinaryExists && (
          <p className="text-[10px] leading-snug text-ink-ghost">
            {t("settings.mcp.binaryMissingHint", {
              defaultValue:
                "HTTP 端点仍可直接连接；若需 Claude Desktop stdio 通道，请将 suji-mcp.exe 放在应用同目录。",
            })}
          </p>
        )}

        {lastError && (
          <div className="rounded-lg border border-red-500/35 bg-red-500/10 px-2 py-1.5 text-[10.5px] leading-snug text-red-500 break-words">
            {lastError}
          </div>
        )}
      </div>

      {/* 权限模式 */}
      <div className="space-y-1.5">
        <label className="block text-[11px] font-body text-ink-faint">
          {t("settings.mcp.modeLabel", { defaultValue: "写入权限模式" })}
        </label>
        <SlidingButtonGroup options={modeOptions} value={config.mode} onChange={handleChangeMode} />
        <p className="text-[10px] leading-relaxed text-ink-ghost px-0.5">
          {config.mode === "safe_write"
            ? t("settings.mcp.modeSafeWriteHint", {
                defaultValue:
                  "允许创建公开笔记及追加/改标签/勾待办；每次修改前都会自动生成可回滚快照。",
              })
            : t("settings.mcp.modeReadonlyHint", {
                defaultValue: "AI 仅可搜索与读取公开笔记及 OCR 文字，不能新建或修改任何笔记。",
              })}
        </p>
      </div>

      {/* 防窥标题索引开关 */}
      <div className="space-y-1">
        <label className="floral-toggle-row flex items-center justify-between h-9 rounded-lg px-2.5 bg-paper/65 border border-paper-deep/30 cursor-pointer">
          <span className="text-[12px] text-ink-soft">
            {t("settings.mcp.allowMaskedLabel", { defaultValue: "允许索引防窥笔记标题与印签" })}
          </span>
          <input
            type="checkbox"
            checked={config.allowMasked}
            disabled={busy !== ""}
            onChange={(e) => handleToggleAllowMasked(e.target.checked)}
            className="sr-only"
          />
          <div
            className={`relative w-8 h-[18px] rounded-full transition-colors duration-250 ease-[cubic-bezier(0.22,1,0.36,1)] ${
              config.allowMasked ? "bg-bamboo" : "bg-paper-deep/50"
            }`}
          >
            <div
              className={`absolute top-[2px] left-[2px] w-[14px] h-[14px] rounded-full bg-white shadow-[0_1px_2px_rgba(0,0,0,0.15)] transition-transform duration-250 ease-[cubic-bezier(0.22,1,0.36,1)] ${
                config.allowMasked ? "translate-x-[14px]" : "translate-x-0"
              }`}
            />
          </div>
        </label>
        <p className="text-[10px] leading-relaxed text-ink-ghost px-0.5">
          {t("settings.mcp.allowMaskedHint", {
            defaultValue:
              "开启后仅允许搜索与列出防窥笔记的标题、分类与印签；正文与 OCR 仍保持脱敏隐藏且禁止写入。",
          })}
        </p>
      </div>

      {/* 监听端口与默认写入分类/标签 */}
      <div className="rounded-xl border border-paper-deep/35 bg-paper/55 p-2.5 space-y-2">
        <div className="grid grid-cols-[88px_minmax(0,1fr)] gap-2 items-center">
          <label className="text-[10.5px] text-ink-faint">
            {t("settings.mcp.portLabel", { defaultValue: "监听端口" })}
          </label>
          <input
            type="number"
            min={1024}
            max={65535}
            value={draft.port}
            onChange={(e) => setDraft((prev) => ({ ...prev, port: e.target.value }))}
            onKeyDown={(e) => {
              if (e.key === "Enter") void handleSaveDraft();
            }}
            className={`h-7 px-2 rounded-lg border bg-cloud/85 text-[11px] font-mono tabular-nums text-ink-soft outline-none ${
              portValid ? "border-paper-deep/45 focus:border-bamboo" : "border-red-500/60"
            }`}
          />

          <label className="text-[10.5px] text-ink-faint">
            {t("settings.mcp.defaultCategoryLabel", { defaultValue: "默认写入分类" })}
          </label>
          <input
            type="text"
            list={categories.length > 0 ? categoryListId : undefined}
            value={draft.defaultWriteCategory}
            onChange={(e) =>
              setDraft((prev) => ({ ...prev, defaultWriteCategory: e.target.value }))
            }
            onKeyDown={(e) => {
              if (e.key === "Enter") void handleSaveDraft();
            }}
            placeholder={t("settings.mcp.defaultCategoryPlaceholder", {
              defaultValue: "留空归入未分类（支持多级如 工作/AI）",
            })}
            className="h-7 px-2 rounded-lg border border-paper-deep/45 bg-cloud/85 text-[11px] text-ink-soft outline-none focus:border-bamboo"
          />

          <label className="text-[10.5px] text-ink-faint">
            {t("settings.mcp.defaultTagLabel", { defaultValue: "默认写入印签" })}
          </label>
          <input
            type="text"
            value={draft.defaultWriteTag}
            onChange={(e) => setDraft((prev) => ({ ...prev, defaultWriteTag: e.target.value }))}
            onKeyDown={(e) => {
              if (e.key === "Enter") void handleSaveDraft();
            }}
            placeholder={t("settings.mcp.defaultTagPlaceholder", {
              defaultValue: "如 AI整理（留空不自动添加）",
            })}
            className="h-7 px-2 rounded-lg border border-paper-deep/45 bg-cloud/85 text-[11px] text-ink-soft outline-none focus:border-bamboo"
          />
        </div>
        {categories.length > 0 && (
          <datalist id={categoryListId}>
            {categories.map((cat) => (
              <option key={cat} value={cat} />
            ))}
          </datalist>
        )}

        <div className="flex items-center justify-end gap-2 pt-0.5">
          <button
            type="button"
            disabled={busy !== "" || !portValid || !draftDirty}
            onClick={() => void handleSaveDraft()}
            className="h-7 px-3 rounded-lg bg-bamboo text-cloud text-[11px] font-medium hover:bg-bamboo-light active:scale-[0.98] disabled:opacity-40 disabled:cursor-not-allowed transition-all cursor-pointer"
          >
            {busy === "save"
              ? t("settings.mcp.saving", { defaultValue: "保存中…" })
              : t("settings.mcp.saveConfig", { defaultValue: "保存配置" })}
          </button>
        </div>
      </div>

      {/* Bearer Token 管理 */}
      <div className="rounded-xl border border-paper-deep/35 bg-paper/55 p-2.5 space-y-2">
        <div className="flex items-center justify-between gap-2">
          <span className="text-[11px] font-medium text-ink-soft">
            {t("settings.mcp.tokenLabel", { defaultValue: "Bearer 访问令牌" })}
          </span>
          <div className="flex items-center gap-1.5 shrink-0">
            {config.token && (
              <>
                <button
                  type="button"
                  onClick={() => setShowToken((v) => !v)}
                  className="text-[10px] text-ink-faint hover:text-bamboo cursor-pointer"
                >
                  {showToken
                    ? t("settings.mcp.tokenHide", { defaultValue: "隐藏" })
                    : t("settings.mcp.tokenShow", { defaultValue: "显示" })}
                </button>
                <button
                  type="button"
                  onClick={() => void handleCopyToken()}
                  className="text-[10px] text-bamboo hover:underline cursor-pointer"
                >
                  {tokenCopied
                    ? t("settings.mcp.tokenCopied", { defaultValue: "已复制访问令牌" })
                    : t("settings.mcp.tokenCopy", { defaultValue: "复制令牌" })}
                </button>
              </>
            )}
          </div>
        </div>

        <div className="flex items-center gap-1.5">
          <code className="flex-1 min-w-0 h-7 px-2 rounded-lg border border-paper-deep/35 bg-paper-warm/45 flex items-center text-[10.5px] font-mono text-ink-soft truncate select-all">
            {config.token
              ? showToken
                ? config.token
                : maskMcpToken(config.token)
              : t("settings.mcp.tokenNotGenerated", {
                  defaultValue: "启用 MCP 后自动生成 64 位随机令牌",
                })}
          </code>
          {rotateConfirm ? (
            <div className="flex items-center gap-1 shrink-0">
              <button
                type="button"
                disabled={busy !== ""}
                onClick={() => void handleRotateToken()}
                className="h-7 px-2 rounded-lg bg-amber-600 text-white text-[10.5px] hover:bg-amber-700 cursor-pointer disabled:opacity-50"
              >
                {t("settings.mcp.tokenRotateConfirm", { defaultValue: "确认轮换" })}
              </button>
              <button
                type="button"
                onClick={() => setRotateConfirm(false)}
                className="h-7 px-1.5 text-[10.5px] text-ink-ghost hover:text-ink-soft cursor-pointer"
              >
                {t("common.cancel", { defaultValue: "取消" })}
              </button>
            </div>
          ) : (
            <button
              type="button"
              disabled={busy !== ""}
              onClick={() => setRotateConfirm(true)}
              className="h-7 px-2.5 rounded-lg border border-paper-deep/50 text-[10.5px] text-ink-soft hover:text-bamboo hover:border-bamboo/45 cursor-pointer disabled:opacity-50 shrink-0"
            >
              {t("settings.mcp.tokenRotate", { defaultValue: "轮换令牌" })}
            </button>
          )}
        </div>
        <p className="text-[10px] leading-snug text-ink-ghost">
          {t("settings.mcp.tokenRotateHint", {
            defaultValue: "轮换后旧令牌立即失效，需同步更新客户端配置",
          })}
        </p>
      </div>

      {/* 客户端 JSON 配置生成与复制 */}
      <div className="rounded-xl border border-paper-deep/35 bg-paper/55 p-2.5 space-y-2">
        <div className="flex items-center justify-between gap-2">
          <span className="text-[11px] font-medium text-ink-soft">
            {t("settings.mcp.clientConfigTitle", { defaultValue: "一键生成客户端配置" })}
          </span>
          <button
            type="button"
            disabled={!bundle && busy !== ""}
            onClick={() => void handleCopyClientConfig()}
            className="h-6 px-2.5 rounded-md bg-bamboo text-cloud text-[10.5px] font-medium hover:bg-bamboo-light cursor-pointer disabled:opacity-50 shrink-0"
          >
            {clientCopied
              ? t("about.communityCopied", { defaultValue: "已复制 ✓" })
              : t("settings.mcp.copyClientConfig", { defaultValue: "复制配置 JSON" })}
          </button>
        </div>

        <SlidingButtonGroup
          options={clientOptions}
          value={selectedClient}
          onChange={setSelectedClient}
        />

        <p className="text-[10px] leading-snug text-ink-ghost">
          {selectedClient === "claudeDesktop"
            ? t("settings.mcp.clientStdioNote", {
                defaultValue:
                  "通过随包附带的 suji-mcp.exe stdio 通道自动桥接（离线时自动加锁读写）。",
              })
            : t("settings.mcp.clientHttpNote", {
                defaultValue: "使用本机 Loopback HTTP + Bearer Token 直连。",
              })}
        </p>

        {clientPreviewJson && (
          <pre className="max-h-36 overflow-auto rounded-lg border border-paper-deep/35 bg-paper-warm/45 p-2 text-[10px] font-mono leading-relaxed text-ink-soft select-all whitespace-pre-wrap break-all">
            {clientPreviewJson}
          </pre>
        )}
      </div>

      {/* 最近 MCP 操作审计日志 */}
      <div className="rounded-xl border border-paper-deep/35 bg-paper/55 p-2.5 space-y-2">
        <div className="flex items-center justify-between gap-2">
          <button
            type="button"
            onClick={handleToggleAudit}
            className="text-[11px] font-medium text-ink-soft hover:text-bamboo cursor-pointer flex items-center gap-1.5"
          >
            <span>{t("settings.mcp.auditTitle", { defaultValue: "最近 MCP 操作审计" })}</span>
            <span className="text-[10px] font-normal text-ink-ghost">
              {auditExpanded
                ? t("settings.mcp.auditHide", { defaultValue: "收起审计日志" })
                : t("settings.mcp.auditShow", { defaultValue: "展开审计日志" })}
            </span>
          </button>
          {auditExpanded && (
            <button
              type="button"
              disabled={busy !== ""}
              onClick={() => void refreshAuditOnly()}
              className="text-[10px] text-bamboo hover:underline cursor-pointer disabled:opacity-50"
            >
              {t("settings.mcp.auditRefresh", { defaultValue: "刷新" })}
            </button>
          )}
        </div>

        {auditExpanded && (
          <div className="max-h-52 overflow-auto space-y-1.5">
            {auditEntries.length === 0 ? (
              <p className="text-[10px] text-ink-ghost py-1">
                {t("settings.mcp.auditEmpty", { defaultValue: "暂无 MCP 调用或安全审计记录" })}
              </p>
            ) : (
              auditEntries.map((entry) => (
                <div
                  key={entry.id}
                  className="rounded-lg border border-paper-deep/30 bg-cloud/75 px-2 py-1.5 space-y-1 text-[10px]"
                >
                  <div className="flex items-center justify-between gap-1.5">
                    <div className="flex items-center gap-1.5 min-w-0">
                      <span
                        className={`inline-flex items-center leading-none px-1.5 py-[2px] rounded text-[9px] font-medium shrink-0 ${
                          entry.ok ? "bg-bamboo-mist/80 text-bamboo" : "bg-red-500/12 text-red-500"
                        }`}
                      >
                        {entry.ok
                          ? t("settings.mcp.auditOk", { defaultValue: "成功" })
                          : t("settings.mcp.auditFailed", { defaultValue: "拦截/失败" })}
                      </span>
                      <code className="font-mono text-ink-soft truncate">{entry.tool}</code>
                      <span className="text-ink-ghost truncate">· {entry.actor}</span>
                    </div>
                    <span className="text-[9.5px] font-mono text-ink-ghost tabular-nums shrink-0">
                      {formatAuditTime(entry.timestampMs)}
                    </span>
                  </div>
                  <p className="text-ink-faint leading-snug break-words">{entry.summary}</p>
                  <div className="flex items-center justify-between gap-2">
                    {entry.errorCode ? (
                      <code className="text-[9.5px] font-mono text-red-500">{entry.errorCode}</code>
                    ) : (
                      <span />
                    )}
                    {entry.noteId && onOpenNoteHistory && (
                      <button
                        type="button"
                        onClick={() =>
                          onOpenNoteHistory(entry.noteId!, entry.snapshotId ?? undefined)
                        }
                        className="text-[10px] text-bamboo hover:underline cursor-pointer shrink-0"
                      >
                        {entry.snapshotId
                          ? t("settings.mcp.auditViewSnapshot", { defaultValue: "查看改前快照" })
                          : t("settings.mcp.auditViewHistory", { defaultValue: "查看笔记历史" })}
                      </button>
                    )}
                  </div>
                </div>
              ))
            )}
          </div>
        )}
      </div>

      <p className="text-[10px] leading-relaxed text-ink-ghost px-0.5">
        {t("settings.mcp.vaultNeverExposed", {
          defaultValue:
            "私密暗匣与回收站笔记在底层物理隔离，任何 MCP 模式均永不可见、永不可修改或删除。",
        })}
      </p>
    </section>
  );
}
