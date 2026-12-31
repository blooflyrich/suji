import type { TFunction } from "i18next";
import { getUpdateErrorMessage } from "./updateErrors";
import type { UpdateState } from "./types";

export const ABOUT_UPDATE_LABEL_DURATION_MS = 30_000;

export type UpdateNoticeTone = "idle" | "success" | "error";

export interface UpdateInlineNotice {
  tone: UpdateNoticeTone;
  text: string;
}

export interface AboutUpdateReminderState {
  hasPendingUpdate: boolean;
  showText: boolean;
}

const SEMVER_RE = /^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$/;

interface ParsedSemver {
  major: number;
  minor: number;
  patch: number;
  pre: string[];
}

function parseSemver(raw: string | null | undefined): ParsedSemver | null {
  if (!raw) return null;
  const match = raw.trim().match(SEMVER_RE);
  if (!match) return null;
  return {
    major: Number(match[1]),
    minor: Number(match[2]),
    patch: Number(match[3]),
    pre: match[4] ? match[4].split(".") : [],
  };
}

function compareIdentifiers(a: string, b: string): number {
  const aNum = /^\d+$/.test(a);
  const bNum = /^\d+$/.test(b);
  if (aNum && bNum) return Number(a) - Number(b);
  if (aNum) return -1;
  if (bNum) return 1;
  if (a < b) return -1;
  if (a > b) return 1;
  return 0;
}

function compareSemver(a: ParsedSemver, b: ParsedSemver): number {
  if (a.major !== b.major) return a.major - b.major;
  if (a.minor !== b.minor) return a.minor - b.minor;
  if (a.patch !== b.patch) return a.patch - b.patch;
  if (a.pre.length === 0 && b.pre.length === 0) return 0;
  if (a.pre.length === 0) return 1;
  if (b.pre.length === 0) return -1;
  const len = Math.max(a.pre.length, b.pre.length);
  for (let i = 0; i < len; i += 1) {
    if (i >= a.pre.length) return -1;
    if (i >= b.pre.length) return 1;
    const diff = compareIdentifiers(a.pre[i], b.pre[i]);
    if (diff !== 0) return diff;
  }
  return 0;
}

export function isCandidateVersionNewer(
  currentVersion: string | null | undefined,
  latestVersion: string | null | undefined,
): boolean {
  if (!latestVersion) return false;
  const current = parseSemver(currentVersion);
  const latest = parseSemver(latestVersion);
  if (!current || !latest) return true;
  return compareSemver(latest, current) > 0;
}

export function hasPendingUpdate(
  status:
    | (Pick<UpdateState, "latestVersion"> & Partial<Pick<UpdateState, "currentVersion">>)
    | null
    | undefined,
): boolean {
  return isCandidateVersionNewer(status?.currentVersion, status?.latestVersion);
}

export function createAboutUpdateReminderState(
  status:
    | (Pick<UpdateState, "latestVersion"> & Partial<Pick<UpdateState, "currentVersion">>)
    | null
    | undefined,
): AboutUpdateReminderState {
  return {
    hasPendingUpdate: hasPendingUpdate(status),
    showText: false,
  };
}

export function applyAboutUpdateStatus(
  current: AboutUpdateReminderState,
  status:
    | (Pick<UpdateState, "latestVersion"> & Partial<Pick<UpdateState, "currentVersion">>)
    | null
    | undefined,
): AboutUpdateReminderState {
  if (!hasPendingUpdate(status)) {
    return { hasPendingUpdate: false, showText: false };
  }

  if (!current.hasPendingUpdate) {
    return { hasPendingUpdate: true, showText: true };
  }

  return {
    hasPendingUpdate: true,
    showText: current.showText,
  };
}

export function dismissAboutUpdateReminderText(
  current: AboutUpdateReminderState,
): AboutUpdateReminderState {
  return {
    hasPendingUpdate: current.hasPendingUpdate,
    showText: false,
  };
}

export function getUpdateCheckCompletionNotice(
  status: UpdateState,
  translate: TFunction,
): UpdateInlineNotice | null {
  if (status.status === "available") {
    if (!hasPendingUpdate(status)) return null;
    return {
      tone: "success",
      text: translate("settings.update.available", {
        version: status.latestVersion,
        defaultValue: "发现新版本 {{version}}",
      }),
    };
  }

  if (status.status === "idle" && status.checkedAt) {
    return {
      tone: "success",
      text: translate("settings.update.notAvailable", {
        defaultValue: "当前已是最新版本",
      }),
    };
  }

  if (status.status === "failed" && status.lastError) {
    return {
      tone: "error",
      text: getUpdateErrorMessage(status.lastError, translate),
    };
  }

  return null;
}

export function getInitialUpdateStatusNotice(
  status: UpdateState | null | undefined,
  translate: TFunction,
): UpdateInlineNotice | null {
  if (!status) return null;

  if (status.status === "failed" && status.lastError) {
    return {
      tone: "error",
      text: getUpdateErrorMessage(status.lastError, translate),
    };
  }

  if (status.status === "downloaded" && hasPendingUpdate(status)) {
    return {
      tone: "success",
      text: translate("settings.update.downloadedReady", {
        version: status.latestVersion,
        defaultValue: "版本 {{version}} 已下载完成，可立即安装",
      }),
    };
  }

  if (status.status === "downloading" && hasPendingUpdate(status)) {
    return {
      tone: "idle",
      text: translate("settings.update.downloadingStatus", {
        version: status.latestVersion,
        defaultValue: "正在下载版本 {{version}}...",
      }),
    };
  }

  if (status.status === "available" && hasPendingUpdate(status)) {
    return {
      tone: "success",
      text: translate("settings.update.available", {
        version: status.latestVersion,
        defaultValue: "发现新版本 {{version}}",
      }),
    };
  }

  if (status.status === "idle" && status.checkedAt) {
    return {
      tone: "success",
      text: translate("settings.update.notAvailable", {
        defaultValue: "当前已是最新版本",
      }),
    };
  }

  return null;
}

export function formatLastCheckedTime(iso: string | null | undefined): string | null {
  if (!iso) return null;
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return null;
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

export function getUpdateStatusHydrationNotice(
  notice: UpdateInlineNotice | null,
  translate: TFunction,
): UpdateInlineNotice {
  if (notice?.tone === "error") {
    return notice;
  }

  return {
    tone: "idle",
    text: translate("settings.update.loading", {
      defaultValue: "正在读取更新设置...",
    }),
  };
}
