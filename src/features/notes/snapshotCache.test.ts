import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  loadStartupSnapshot,
  sanitizeNotesForSnapshot,
  saveStartupSnapshot,
} from "./snapshotCache";
import type { NoteMetadata } from "./types";

function makeNote(overrides: Partial<NoteMetadata>): NoteMetadata {
  return {
    id: "n-1",
    title: "普通笔记",
    category: "日常",
    kind: "markdown",
    pinned: false,
    privacy: "",
    wordCount: 42,
    preview: "正文摘要内容",
    coverImage: "images/cover.png",
    tags: ["工作"],
    createdAt: "2026-12-01T10:00:00Z",
    updatedAt: "2026-12-02T10:00:00Z",
    fileName: "n-1.md",
    ...overrides,
  };
}

describe("snapshotCache", () => {
  const store = new Map<string, string>();

  beforeEach(() => {
    store.clear();
    vi.stubGlobal("localStorage", {
      getItem: (key: string) => store.get(key) ?? null,
      setItem: (key: string, value: string) => {
        store.set(key, value);
      },
      removeItem: (key: string) => {
        store.delete(key);
      },
      clear: () => {
        store.clear();
      },
    });
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("drops vault notes and strips preview/coverImage from masked notes", () => {
    const sanitized = sanitizeNotesForSnapshot([
      makeNote({ id: "normal-1", privacy: "", preview: "hello", coverImage: "images/a.png" }),
      makeNote({ id: "vault-1", privacy: "vault", title: "机密密码", preview: "secret" }),
      makeNote({
        id: "masked-1",
        privacy: "masked",
        title: "账户备注",
        preview: "敏感摘要",
        coverImage: "images/secret.png",
        coverIsLeading: true,
      }),
    ]);

    expect(sanitized.map((n) => n.id)).toEqual(["normal-1", "masked-1"]);
    expect(sanitized[0].preview).toBe("hello");
    expect(sanitized[0].coverImage).toBe("images/a.png");
    expect(sanitized[1].preview).toBe("");
    expect(sanitized[1].coverImage).toBeUndefined();
    expect(sanitized[1].coverIsLeading).toBeUndefined();
  });

  it("round-trips sanitized notes and categories through localStorage", () => {
    saveStartupSnapshot(
      [
        makeNote({ id: "a", title: "测试 A" }),
        makeNote({ id: "v", privacy: "vault", title: "不应持久化" }),
      ],
      ["日常", "工作/复盘"],
    );

    const loaded = loadStartupSnapshot();
    expect(loaded).not.toBeNull();
    expect(loaded?.notes.map((n) => n.id)).toEqual(["a"]);
    expect(loaded?.categories).toEqual(["日常", "工作/复盘"]);
  });

  it("returns null gracefully when localStorage contains malformed JSON", () => {
    localStorage.setItem("suji-notes-snapshot-v1", "{broken");
    expect(loadStartupSnapshot()).toBeNull();
  });
});
