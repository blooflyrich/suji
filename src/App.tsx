import { lazy, Suspense, useEffect } from "react";
import "./App.css";
import { ContextMenuProvider } from "./components/ContextMenu";
import { ToastContainer } from "./components/Toast";
import { tabToIndentListener } from "indent-textarea";
import { getConfig, syncConfigCache } from "./features/settings/api";
import {
  applyFontConfig,
  applyLiquidGlassCards,
  applyTheme,
  watchSystemTheme,
} from "./features/settings/theme";
import type { AppConfig, ThemeOption } from "./features/settings/types";
import { getInitialRoute } from "./features/windows/windowRoutes";
import { syncLanguage } from "./locales";
import { listen } from "@tauri-apps/api/event";

const MainWindow = lazy(() =>
  import("./components/MainWindow").then((m) => ({ default: m.MainWindow })),
);
const NotePad = lazy(() => import("./components/NotePad").then((m) => ({ default: m.NotePad })));
const TileShowcase = lazy(() =>
  import("./components/TileShowcase").then((m) => ({ default: m.TileShowcase })),
);

function App() {
  const route = getInitialRoute();
  const activeView = route.view;

  useEffect(() => {
    let cleanup = () => {};
    getConfig()
      .then((config) => {
        const theme = (config.theme || "system") as ThemeOption;
        applyTheme(
          theme,
          config.paperTheme,
          config.paperTexture,
          config.accentMode,
          config.monetTintPaper,
        );
        applyLiquidGlassCards(Boolean(config.liquidGlassCards));
        applyFontConfig(config.fontChoice, config.customFontFamily);
        cleanup = watchSystemTheme(
          theme,
          config.paperTheme,
          config.paperTexture,
          config.accentMode,
          config.monetTintPaper,
        );
        document.documentElement.style.setProperty(
          "--tab-indent-size",
          String(config.tabIndentSize ?? 2),
        );
        void syncLanguage(config.locale);
      })
      .catch(() => {});
    return () => cleanup();
  }, []);

  useEffect(() => {
    let themeCleanup = () => {};
    const unlisten = listen<AppConfig>("config-changed", (event) => {
      syncConfigCache(event.payload);
      const theme = (event.payload.theme || "system") as ThemeOption;
      applyTheme(
        theme,
        event.payload.paperTheme,
        event.payload.paperTexture,
        event.payload.accentMode,
        event.payload.monetTintPaper,
      );
      applyLiquidGlassCards(Boolean(event.payload.liquidGlassCards));
      applyFontConfig(event.payload.fontChoice, event.payload.customFontFamily);
      themeCleanup();
      themeCleanup = watchSystemTheme(
        theme,
        event.payload.paperTheme,
        event.payload.paperTexture,
        event.payload.accentMode,
        event.payload.monetTintPaper,
      );
      document.documentElement.style.setProperty(
        "--tab-indent-size",
        String(event.payload.tabIndentSize ?? 2),
      );
      void syncLanguage(event.payload.locale);
    });
    return () => {
      themeCleanup();
      void unlisten.then((fn) => fn());
    };
  }, []);

  useEffect(() => {
    const handleTab = (event: KeyboardEvent) => {
      const target = event.target;
      if (!(target instanceof HTMLTextAreaElement)) return;
      if (target.dataset.tabIndent !== "true") return;
      tabToIndentListener(event);
    };
    window.addEventListener("keydown", handleTab, true);
    return () => window.removeEventListener("keydown", handleTab, true);
  }, []);

  useEffect(() => {
    const isWindows =
      navigator.userAgent.includes("Windows") || navigator.platform.toLowerCase().startsWith("win");
    if (!isWindows) return;

    const preventSystemMenu = (e: KeyboardEvent) => {
      if (e.altKey && e.code === "Space") {
        e.preventDefault();
      }
    };
    document.addEventListener("keydown", preventSystemMenu, true);
    return () => document.removeEventListener("keydown", preventSystemMenu, true);
  }, []);

  return (
    <ContextMenuProvider>
      <div className="app-window-shell h-full font-body text-ink overflow-hidden">
        <Suspense fallback={null}>
          {activeView === "main" ? (
            <MainWindow />
          ) : activeView === "notepad" ? (
            <NotePad initialNoteId={route.noteId} />
          ) : (
            <TileShowcase noteId={route.noteId} />
          )}
        </Suspense>
        <ToastContainer />
      </div>
    </ContextMenuProvider>
  );
}

export default App;
