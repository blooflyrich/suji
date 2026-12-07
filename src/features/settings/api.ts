import { invoke } from "@tauri-apps/api/core";
import { open } from "@tauri-apps/plugin-dialog";
import type { AppConfig, ViewMode } from "./types";

export interface ShortcutCheckResult {
  available: boolean;
  conflictType: "none" | "current" | "invalid" | "system" | "registered" | "unknown";
  message: string;
}

const CONFIG_CACHE_TTL_MS = 1500;
let cachedConfigEntry: { value: AppConfig; expiresAt: number } | null = null;
let inflightConfigRequest: Promise<AppConfig> | null = null;

/** 收到跨窗口 config-changed 时原地同步短时缓存，避免后续读到旧配置。 */
export function syncConfigCache(config: AppConfig): void {
  cachedConfigEntry = { value: config, expiresAt: Date.now() + CONFIG_CACHE_TTL_MS };
}

export function getConfig(options?: { fresh?: boolean }): Promise<AppConfig> {
  if (!options?.fresh) {
    if (cachedConfigEntry && Date.now() < cachedConfigEntry.expiresAt) {
      return Promise.resolve(cachedConfigEntry.value);
    }
    if (inflightConfigRequest) {
      return inflightConfigRequest;
    }
  }
  const req = invoke<AppConfig>("config_get")
    .then((config) => {
      cachedConfigEntry = { value: config, expiresAt: Date.now() + CONFIG_CACHE_TTL_MS };
      return config;
    })
    .finally(() => {
      if (inflightConfigRequest === req) {
        inflightConfigRequest = null;
      }
    });
  inflightConfigRequest = req;
  return req;
}

export function saveConfig(config: AppConfig): Promise<AppConfig> {
  cachedConfigEntry = null;
  return invoke<AppConfig>("config_save", { config }).then((saved) => {
    cachedConfigEntry = { value: saved, expiresAt: Date.now() + CONFIG_CACHE_TTL_MS };
    return saved;
  });
}

export function checkGlobalShortcut(shortcut: string): Promise<ShortcutCheckResult> {
  return invoke("global_shortcut_check", { shortcut });
}

export async function chooseDataDirectory(): Promise<string | null> {
  const path = await open({
    directory: true,
    multiple: false,
  });

  return typeof path === "string" ? path : null;
}

export function migrateDataDir(newDataDir: string): Promise<AppConfig> {
  cachedConfigEntry = null;
  return invoke<AppConfig>("config_migrate_data_dir", { newDataDir }).then((saved) => {
    cachedConfigEntry = { value: saved, expiresAt: Date.now() + CONFIG_CACHE_TTL_MS };
    return saved;
  });
}

export async function chooseBackgroundImage(): Promise<string | null> {
  const path = await open({
    directory: false,
    multiple: false,
    filters: [{ name: "Images", extensions: ["png", "jpg", "jpeg", "webp", "gif"] }],
  });

  return typeof path === "string" ? path : null;
}

export function normalizeViewMode(value: string): ViewMode {
  if (value === "edit" || value === "split" || value === "preview") {
    return value;
  }

  return "split";
}

let cachedSystemFonts: string[] | null = null;
let inflightSystemFonts: Promise<string[]> | null = null;

/** 枚举本机已安装字体（Windows GDI，带会话内缓存）。 */
export function listSystemFonts(options?: { fresh?: boolean }): Promise<string[]> {
  if (!options?.fresh) {
    if (cachedSystemFonts) return Promise.resolve(cachedSystemFonts);
    if (inflightSystemFonts) return inflightSystemFonts;
  }
  const req = invoke<string[]>("system_list_fonts")
    .then((fonts) => {
      cachedSystemFonts = fonts;
      return fonts;
    })
    .finally(() => {
      if (inflightSystemFonts === req) inflightSystemFonts = null;
    });
  inflightSystemFonts = req;
  return req;
}
