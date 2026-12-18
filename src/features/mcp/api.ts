import { invoke } from "@tauri-apps/api/core";
import { writeText } from "@tauri-apps/plugin-clipboard-manager";
import type {
  McpAuditEntry,
  McpClientConfigBundle,
  McpClientTarget,
  McpConfig,
  McpStatus,
} from "./types";

export const DEFAULT_MCP_PORT = 17325;

export function getMcpConfig(): Promise<McpConfig> {
  return invoke("mcp_get_config");
}

export function saveMcpConfig(config: McpConfig): Promise<McpConfig> {
  return invoke("mcp_save_config", { config });
}

export function getMcpStatus(): Promise<McpStatus> {
  return invoke("mcp_get_status");
}

export function regenerateMcpToken(): Promise<McpConfig> {
  return invoke("mcp_regenerate_token");
}

export function getMcpClientConfig(): Promise<McpClientConfigBundle> {
  return invoke("mcp_get_client_config");
}

export function listMcpAudit(limit = 50): Promise<McpAuditEntry[]> {
  return invoke("mcp_list_audit", { limit });
}

export function validateMcpPort(port: number): boolean {
  return Number.isInteger(port) && port >= 1024 && port <= 65535;
}

export function maskMcpToken(token: string): string {
  const clean = token.trim();
  if (!clean) return "";
  if (clean.length <= 12) return "••••••••";
  return `${clean.slice(0, 6)}••••••••${clean.slice(-6)}`;
}

export function formatClientConfigJson(
  bundle: McpClientConfigBundle,
  target: McpClientTarget,
): string {
  const payload = bundle.clients[target];
  return JSON.stringify(payload, null, 2);
}

export function maskClientConfigPreview(jsonText: string, token: string): string {
  const clean = token.trim();
  if (!clean || !jsonText.includes(clean)) return jsonText;
  return jsonText.split(clean).join(maskMcpToken(clean));
}

export interface McpDraftFields {
  port: string;
  defaultWriteCategory: string;
  defaultWriteTag: string;
}

export function normalizeCategoryDraft(raw: string): string {
  return raw
    .trim()
    .replace(/^\/+|\/+$/g, "")
    .replace(/\/+/g, "/");
}

export function normalizeTagDraft(raw: string): string {
  return raw.trim().replace(/^#+/, "");
}

export function isMcpDraftDirty(config: McpConfig, draft: McpDraftFields): boolean {
  const trimmedPort = draft.port.trim();
  const portValue = trimmedPort === "" ? String(DEFAULT_MCP_PORT) : trimmedPort;
  return (
    portValue !== String(config.port || DEFAULT_MCP_PORT) ||
    normalizeCategoryDraft(draft.defaultWriteCategory) !==
      normalizeCategoryDraft(config.defaultWriteCategory) ||
    normalizeTagDraft(draft.defaultWriteTag) !== normalizeTagDraft(config.defaultWriteTag)
  );
}

export function buildMcpConfigFromDraft(
  config: McpConfig,
  draft: McpDraftFields,
): { ok: true; config: McpConfig } | { ok: false; error: "invalidPort" } {
  const rawPort = draft.port.trim();
  const parsedPort = rawPort === "" ? DEFAULT_MCP_PORT : Number(rawPort);
  if (!validateMcpPort(parsedPort)) {
    return { ok: false, error: "invalidPort" };
  }
  return {
    ok: true,
    config: {
      ...config,
      port: parsedPort,
      defaultWriteCategory: normalizeCategoryDraft(draft.defaultWriteCategory),
      defaultWriteTag: normalizeTagDraft(draft.defaultWriteTag),
    },
  };
}

/**
 * 优先走 Tauri 原生剪贴板插件写入文本，避免 WebView2 在异步 `invoke` 后丢失临时用户手势导致
 * `navigator.clipboard.writeText` 静默拒绝；非 Tauri 环境下无缝回退浏览器 Clipboard API。
 */
export async function copyTextToClipboard(text: string): Promise<void> {
  try {
    await writeText(text);
    return;
  } catch {
    if (typeof navigator !== "undefined" && navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text);
      return;
    }
    throw new Error("Clipboard unavailable");
  }
}
