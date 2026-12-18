export type McpMode = "readonly" | "safe_write";

export type McpClientTarget = "antigravity" | "claudeDesktop" | "cursor";

export interface McpConfig {
  enabled: boolean;
  mode: McpMode;
  allowMasked: boolean;
  defaultWriteCategory: string;
  defaultWriteTag: string;
  port: number;
  token: string;
}

export interface McpStatus {
  enabled: boolean;
  running: boolean;
  mode: McpMode;
  allowMasked: boolean;
  configuredPort: number;
  activePort?: number | null;
  endpoint?: string | null;
  protocolVersion: string;
  mcpBinaryPath: string;
  mcpBinaryExists: boolean;
  lastError?: string | null;
}

export interface McpClientConfigs {
  antigravity: unknown;
  claudeDesktop: unknown;
  cursor: unknown;
}

export interface McpClientConfigBundle {
  endpoint: string;
  mcpBinaryPath: string;
  mcpBinaryExists: boolean;
  stdioSnippet: unknown;
  httpSnippet: unknown;
  clients: McpClientConfigs;
}

export interface McpAuditEntry {
  id: string;
  timestampMs: number;
  tool: string;
  action: string;
  actor: string;
  ok: boolean;
  noteId?: string | null;
  snapshotId?: string | null;
  summary: string;
  errorCode?: string | null;
}
