import { invoke } from "@tauri-apps/api/core";
import { beforeEach, describe, expect, test, vi } from "vitest";
import { getErrorMessage } from "../notes/api";
import {
  DEFAULT_MCP_PORT,
  buildMcpConfigFromDraft,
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
} from "./api";
import type { McpClientConfigBundle, McpConfig, McpStatus } from "./types";

vi.mock("@tauri-apps/api/core", () => ({
  invoke: vi.fn(),
}));

vi.mock("@tauri-apps/plugin-clipboard-manager", () => ({
  writeText: vi.fn(() => Promise.resolve()),
}));

const mockedInvoke = vi.mocked(invoke);

const sampleConfig: McpConfig = {
  enabled: true,
  mode: "safe_write",
  allowMasked: false,
  defaultWriteCategory: "工作/AI",
  defaultWriteTag: "AI整理",
  port: 17325,
  token: "abcdef1234567890abcdef1234567890abcdef1234567890abcdef1234567890",
};

const sampleStatus: McpStatus = {
  enabled: true,
  running: true,
  mode: "safe_write",
  allowMasked: false,
  configuredPort: 17325,
  activePort: 17325,
  endpoint: "http://127.0.0.1:17325/mcp",
  protocolVersion: "2025-03-26",
  mcpBinaryPath: "C:\\Program Files\\Suji\\suji-mcp.exe",
  mcpBinaryExists: true,
  lastError: null,
};

const sampleBundle: McpClientConfigBundle = {
  endpoint: "http://127.0.0.1:17325/mcp",
  mcpBinaryPath: "C:\\Program Files\\Suji\\suji-mcp.exe",
  mcpBinaryExists: true,
  stdioSnippet: { command: "C:\\Program Files\\Suji\\suji-mcp.exe", args: [] },
  httpSnippet: {
    url: "http://127.0.0.1:17325/mcp",
    headers: { Authorization: "Bearer abcdef" },
  },
  clients: {
    antigravity: {
      mcpServers: {
        suji: {
          serverUrl: "http://127.0.0.1:17325/mcp",
          headers: { Authorization: "Bearer abcdef" },
        },
      },
    },
    claudeDesktop: {
      mcpServers: {
        suji: {
          command: "C:\\Program Files\\Suji\\suji-mcp.exe",
          args: [],
        },
      },
    },
    cursor: {
      mcpServers: {
        suji: {
          url: "http://127.0.0.1:17325/mcp",
          headers: { Authorization: "Bearer abcdef" },
        },
      },
    },
  },
};

describe("mcp api and helpers", () => {
  beforeEach(() => {
    mockedInvoke.mockReset();
  });

  test("invokes all 6 MCP Tauri commands with expected signatures", async () => {
    mockedInvoke.mockResolvedValueOnce(sampleConfig);
    await expect(getMcpConfig()).resolves.toBe(sampleConfig);
    expect(mockedInvoke).toHaveBeenLastCalledWith("mcp_get_config");

    mockedInvoke.mockResolvedValueOnce(sampleConfig);
    await expect(saveMcpConfig(sampleConfig)).resolves.toBe(sampleConfig);
    expect(mockedInvoke).toHaveBeenLastCalledWith("mcp_save_config", { config: sampleConfig });

    mockedInvoke.mockResolvedValueOnce(sampleStatus);
    await expect(getMcpStatus()).resolves.toBe(sampleStatus);
    expect(mockedInvoke).toHaveBeenLastCalledWith("mcp_get_status");

    mockedInvoke.mockResolvedValueOnce(sampleConfig);
    await expect(regenerateMcpToken()).resolves.toBe(sampleConfig);
    expect(mockedInvoke).toHaveBeenLastCalledWith("mcp_regenerate_token");

    mockedInvoke.mockResolvedValueOnce(sampleBundle);
    await expect(getMcpClientConfig()).resolves.toBe(sampleBundle);
    expect(mockedInvoke).toHaveBeenLastCalledWith("mcp_get_client_config");

    mockedInvoke.mockResolvedValueOnce([]);
    await expect(listMcpAudit(30)).resolves.toEqual([]);
    expect(mockedInvoke).toHaveBeenLastCalledWith("mcp_list_audit", { limit: 30 });
  });

  test("validates ports, masks tokens, and formats client JSON configs", () => {
    expect(validateMcpPort(DEFAULT_MCP_PORT)).toBe(true);
    expect(validateMcpPort(1024)).toBe(true);
    expect(validateMcpPort(65535)).toBe(true);
    expect(validateMcpPort(80)).toBe(false);
    expect(validateMcpPort(70000)).toBe(false);
    expect(validateMcpPort(17325.5)).toBe(false);

    expect(maskMcpToken("")).toBe("");
    expect(maskMcpToken("short")).toBe("••••••••");
    expect(maskMcpToken(sampleConfig.token)).toBe("abcdef••••••••567890");

    const agJson = formatClientConfigJson(sampleBundle, "antigravity");
    expect(agJson).toContain('"serverUrl": "http://127.0.0.1:17325/mcp"');
    const claudeJson = formatClientConfigJson(sampleBundle, "claudeDesktop");
    expect(claudeJson).toContain("suji-mcp.exe");
    const cursorJson = formatClientConfigJson(sampleBundle, "cursor");
    expect(cursorJson).toContain('"url": "http://127.0.0.1:17325/mcp"');

    const previewMasked = maskClientConfigPreview(
      `{"headers":{"Authorization":"Bearer ${sampleConfig.token}"}}`,
      sampleConfig.token,
    );
    expect(previewMasked).toContain("Bearer abcdef••••••••567890");
    expect(previewMasked).not.toContain(sampleConfig.token);
  });

  test("tracks draft dirtiness and normalizes draft fields before saving", () => {
    expect(
      isMcpDraftDirty(sampleConfig, {
        port: "17325",
        defaultWriteCategory: "/工作/AI/",
        defaultWriteTag: "#AI整理",
      }),
    ).toBe(false);

    expect(
      isMcpDraftDirty(sampleConfig, {
        port: "17326",
        defaultWriteCategory: "工作/AI",
        defaultWriteTag: "AI整理",
      }),
    ).toBe(true);

    expect(
      buildMcpConfigFromDraft(sampleConfig, {
        port: "80",
        defaultWriteCategory: "工作",
        defaultWriteTag: "AI",
      }),
    ).toEqual({ ok: false, error: "invalidPort" });

    expect(
      buildMcpConfigFromDraft(sampleConfig, {
        port: "17330",
        defaultWriteCategory: "/生活//复盘/",
        defaultWriteTag: "#随记",
      }),
    ).toEqual({
      ok: true,
      config: {
        ...sampleConfig,
        port: 17330,
        defaultWriteCategory: "生活/复盘",
        defaultWriteTag: "随记",
      },
    });
  });

  test("localizes new MCP and snapshot AppError codes", () => {
    expect(getErrorMessage({ code: "invalidMcpPort", message: "bad port" })).toContain("1024");
    expect(getErrorMessage({ code: "snapshotNotFound", message: "missing" })).toContain("快照");
    expect(getErrorMessage({ code: "unsupportedPlatform", message: "android" })).toContain("平台");
  });
});
