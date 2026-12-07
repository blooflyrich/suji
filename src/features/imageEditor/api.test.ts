import { invoke } from "@tauri-apps/api/core";
import { beforeEach, describe, expect, test, vi } from "vitest";
import {
  deleteAnnotations,
  getAttachment,
  loadAnnotations,
  restoreOriginal,
  saveAnnotations,
  saveAttachment,
  saveOriginal,
} from "./api";

vi.mock("@tauri-apps/api/core", () => ({
  invoke: vi.fn(),
  convertFileSrc: vi.fn((p: string) => `asset://${p}`),
}));

const mockedInvoke = vi.mocked(invoke);

describe("imageEditor raw binary attachment api", () => {
  beforeEach(() => {
    mockedInvoke.mockReset();
  });

  test("saveAttachment sends raw Uint8Array with x-attachment-ext header", async () => {
    const bytes = new Uint8Array([137, 80, 78, 71]);
    mockedInvoke.mockResolvedValue("/attachments/abc.png");

    await expect(saveAttachment(bytes, "png")).resolves.toBe("/attachments/abc.png");
    expect(invoke).toHaveBeenCalledWith("attachments_save", bytes, {
      headers: { "x-attachment-ext": "png" },
    });
  });

  test("saveOriginal percent-encodes non-ASCII names in x-attachment-name header", async () => {
    const bytes = new Uint8Array([1, 2, 3]);
    mockedInvoke.mockResolvedValue("originals/test.png");

    await expect(saveOriginal("笔记 封面.png", bytes)).resolves.toBe("originals/test.png");
    expect(invoke).toHaveBeenCalledWith("attachments_save_original", bytes, {
      headers: { "x-attachment-name": encodeURIComponent("笔记 封面.png") },
    });
  });

  test("getAttachment converts ArrayBuffer response into Uint8Array", async () => {
    const buf = new Uint8Array([10, 20, 30, 40]).buffer;
    mockedInvoke.mockResolvedValue(buf);

    const out = await getAttachment("attachments/a.png");
    expect(out).toBeInstanceOf(Uint8Array);
    expect(Array.from(out)).toEqual([10, 20, 30, 40]);
    expect(invoke).toHaveBeenCalledWith("attachments_get", { reference: "attachments/a.png" });
  });

  test("restoreOriginal converts ArrayBuffer response into Uint8Array", async () => {
    const buf = new Uint8Array([99, 88, 77]).buffer;
    mockedInvoke.mockResolvedValue(buf);

    const out = await restoreOriginal("a.png");
    expect(out).toBeInstanceOf(Uint8Array);
    expect(Array.from(out)).toEqual([99, 88, 77]);
    expect(invoke).toHaveBeenCalledWith("attachments_restore_original", { name: "a.png" });
  });

  test("saveAnnotations / loadAnnotations / deleteAnnotations invoke sidecar commands", async () => {
    mockedInvoke.mockResolvedValueOnce("annotations/a.png.json");
    await expect(saveAnnotations("a.png", '{"version":1}')).resolves.toBe("annotations/a.png.json");
    expect(invoke).toHaveBeenCalledWith("attachments_save_annotations", {
      name: "a.png",
      json: '{"version":1}',
    });

    mockedInvoke.mockResolvedValueOnce('{"version":1}');
    await expect(loadAnnotations("a.png")).resolves.toBe('{"version":1}');
    expect(invoke).toHaveBeenCalledWith("attachments_load_annotations", { name: "a.png" });

    mockedInvoke.mockResolvedValueOnce(true);
    await expect(deleteAnnotations("a.png")).resolves.toBe(true);
    expect(invoke).toHaveBeenCalledWith("attachments_delete_annotations", { name: "a.png" });
  });
});
