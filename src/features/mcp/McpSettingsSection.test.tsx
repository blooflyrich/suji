import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, test, vi } from "vitest";
import { McpSettingsSection } from "./McpSettingsSection";
import type { McpAuditEntry, McpClientConfigBundle, McpConfig, McpStatus } from "./types";

vi.mock("@tauri-apps/api/event", () => ({
  listen: vi.fn(() => Promise.resolve(() => {})),
}));

vi.mock("@tauri-apps/plugin-clipboard-manager", () => ({
  writeText: vi.fn(() => Promise.resolve()),
}));

const baseConfig: McpConfig = {
  enabled: true,
  mode: "safe_write",
  allowMasked: false,
  defaultWriteCategory: "工作/AI",
  defaultWriteTag: "AI整理",
  port: 17325,
  token: "abcdef1234567890abcdef1234567890abcdef1234567890abcdef1234567890",
};

const baseStatus: McpStatus = {
  enabled: true,
  running: true,
  mode: "safe_write",
  allowMasked: false,
  configuredPort: 17325,
  activePort: 17326,
  endpoint: "http://127.0.0.1:17326/mcp",
  protocolVersion: "2025-03-26",
  mcpBinaryPath: "C:\\Program Files\\Suji\\suji-mcp.exe",
  mcpBinaryExists: true,
  lastError: null,
};

const baseBundle: McpClientConfigBundle = {
  endpoint: "http://127.0.0.1:17326/mcp",
  mcpBinaryPath: "C:\\Program Files\\Suji\\suji-mcp.exe",
  mcpBinaryExists: true,
  stdioSnippet: { command: "C:\\Program Files\\Suji\\suji-mcp.exe", args: [] },
  httpSnippet: {
    url: "http://127.0.0.1:17326/mcp",
    headers: { Authorization: `Bearer ${baseConfig.token}` },
  },
  clients: {
    antigravity: {
      mcpServers: {
        suji: {
          serverUrl: "http://127.0.0.1:17326/mcp",
          headers: { Authorization: `Bearer ${baseConfig.token}` },
        },
      },
    },
    claudeDesktop: {
      mcpServers: {
        suji: { command: "C:\\Program Files\\Suji\\suji-mcp.exe", args: [] },
      },
    },
    cursor: {
      mcpServers: {
        suji: {
          url: "http://127.0.0.1:17326/mcp",
          headers: { Authorization: `Bearer ${baseConfig.token}` },
        },
      },
    },
  },
};

const sampleAudit: McpAuditEntry[] = [
  {
    id: "aud-1",
    timestampMs: 1765540000000,
    tool: "suji_append_note",
    action: "write",
    actor: "mcp:antigravity",
    ok: true,
    noteId: "note-1",
    snapshotId: "1765540000000_abcd1234_mcp_append",
    summary: "追加 24 字到《周报》",
    errorCode: null,
  },
];

describe("McpSettingsSection", () => {
  test("renders running status, port fallback notice, masked token, and Antigravity config", () => {
    const markup = renderToStaticMarkup(
      <McpSettingsSection
        active
        categories={["工作", "工作/AI"]}
        initialConfig={baseConfig}
        initialStatus={baseStatus}
        initialBundle={baseBundle}
        initialClient="antigravity"
      />,
    );

    expect(markup).toContain("本地 MCP Server（AI 连接）");
    expect(markup).toContain("运行中");
    expect(markup).toContain("suji-mcp.exe 已就绪");
    expect(markup).toContain("http://127.0.0.1:17326/mcp");
    expect(markup).toContain("配置端口 17325 已被占用，已自动顺延监听 17326");
    expect(markup).toContain("abcdef••••••••567890");
    expect(markup).not.toContain(`Bearer ${baseConfig.token}`);
    expect(markup).toContain("serverUrl");
    expect(markup).toContain("暗匣");
  });

  test("renders Claude Desktop stdio snippet, missing binary warning, and lastError", () => {
    const markup = renderToStaticMarkup(
      <McpSettingsSection
        active
        initialConfig={{ ...baseConfig, mode: "readonly" }}
        initialStatus={{
          ...baseStatus,
          running: false,
          activePort: null,
          mcpBinaryExists: false,
          lastError: "无法绑定 127.0.0.1:17325",
        }}
        initialBundle={{ ...baseBundle, mcpBinaryExists: false }}
        initialClient="claudeDesktop"
      />,
    );

    expect(markup).toContain("启动异常");
    expect(markup).toContain("未找到 suji-mcp.exe");
    expect(markup).toContain("无法绑定 127.0.0.1:17325");
    expect(markup).toContain("suji-mcp.exe stdio 通道自动桥接");
    expect(markup).toContain("AI 仅可搜索与读取公开笔记及 OCR 文字");
  });

  test("renders audit entries with snapshot history jump action", () => {
    const markup = renderToStaticMarkup(
      <McpSettingsSection
        active
        initialConfig={baseConfig}
        initialStatus={baseStatus}
        initialBundle={baseBundle}
        initialAudit={sampleAudit}
        initialAuditExpanded
        onOpenNoteHistory={vi.fn()}
      />,
    );

    expect(markup).toContain("suji_append_note");
    expect(markup).toContain("mcp:antigravity");
    expect(markup).toContain("追加 24 字到《周报》");
    expect(markup).toContain("查看改前快照");
  });
});
