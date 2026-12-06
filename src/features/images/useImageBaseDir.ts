import { useState, useEffect, useRef } from "react";
import { listen } from "@tauri-apps/api/event";
import { getImagesBaseDir } from "./api";
import { getConfig } from "../settings/api";
import type { AppConfig } from "../settings/types";

const IMAGE_BASE_DIR_CACHE_KEY = "suji-image-base-dir-v1";

function loadCachedImageBaseDir(): string | null {
  try {
    const cached = localStorage.getItem(IMAGE_BASE_DIR_CACHE_KEY);
    return cached && cached.trim().length > 0 ? cached : null;
  } catch {
    return null;
  }
}

export function useImageBaseDir(): string | null {
  const [dir, setDir] = useState<string | null>(() => loadCachedImageBaseDir());
  const lastDataDirRef = useRef<string | null>(null);
  useEffect(() => {
    let active = true;
    const refresh = () => {
      getImagesBaseDir()
        .then((next) => {
          if (!active) return;
          setDir((prev) => (prev === next ? prev : next));
          try {
            if (next) localStorage.setItem(IMAGE_BASE_DIR_CACHE_KEY, next);
          } catch {
            // 忽略受限存储环境
          }
        })
        .catch(() => {});
    };
    refresh();
    void getConfig()
      .then((cfg) => {
        if (active && cfg.dataDir) {
          lastDataDirRef.current = cfg.dataDir;
        }
      })
      .catch(() => {});
    const unlistenPromise = listen<AppConfig>("config-changed", (event) => {
      const nextDataDir = event.payload?.dataDir;
      if (nextDataDir && lastDataDirRef.current === nextDataDir) {
        return;
      }
      if (nextDataDir) {
        lastDataDirRef.current = nextDataDir;
      }
      refresh();
    });
    return () => {
      active = false;
      void unlistenPromise.then((unlisten) => unlisten()).catch(() => {});
    };
  }, []);
  return dir;
}
