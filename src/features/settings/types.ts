export type ViewMode = "edit" | "split" | "preview";

export type ThemeOption = "light" | "dark" | "system";

export type PaperThemeId = "xuan" | "frost" | "bamboo-mist" | "parchment-dark" | "pine-ink";

export type AccentMode = "paper" | "monet";

export type PaperTexture = "off" | "subtle" | "rich";

export type DefaultNoteKind = "markdown" | "plain";

export type ReadingWidth = "comfortable" | "full";

export type FontChoice = "harmony" | "system" | "serif" | "custom";

export type TileColorMode = "system" | "custom";
export type BackgroundFit = "cover" | "contain" | "repeat";

export interface AppConfig {
  locale: string;
  dataDir: string;
  globalShortcut: string;
  closeToTray: boolean;
  autostart: boolean;
  defaultViewMode: string;
  noteAutoSave: boolean;
  noteSurfaceAutoSave: boolean;
  tileColor: string;
  tileColorMode: TileColorMode;
  theme: ThemeOption;
  paperTheme?: PaperThemeId;
  accentMode?: AccentMode;
  monetTintPaper?: boolean;
  paperTexture?: PaperTexture;
  liquidGlassCards?: boolean;
  showVaultTopbarButton?: boolean;
  vaultPinHash?: string;
  defaultNoteKind?: DefaultNoteKind;
  readingWidth?: ReadingWidth;
  fontSize: number;
  fontChoice?: FontChoice;
  customFontFamily?: string;
  surfaceFontSize: number;
  tabIndentSize: number;
  externalFileAutoSave: boolean;
  rememberSurfaceSize: boolean;
  tileCtrlClose: boolean;
  tileDoubleClickToEdit: boolean;
  tileSaveReturnsToPin: boolean;
  tileRenderMarkdown: boolean;
  renderHtmlMarkdown: boolean;
  splitScrollSync: boolean;
  surfaceWidth?: number;
  surfaceHeight?: number;
  toggleVisibilityShortcut: string;
  openAtCursor: boolean;
  autoOcrEnabled?: boolean;
  backgroundImagePath?: string;
  backgroundFit?: BackgroundFit;
  backgroundDim?: number;
  backgroundBlur?: number;
  backgroundScale?: number;
  backgroundPositionX?: number;
  backgroundPositionY?: number;
}
