import { beforeEach, describe, expect, it, vi } from "vitest";
import { invoke } from "@tauri-apps/api/core";
import {
  getErrorMessage,
  ocrBackfillStatus,
  ocrGetForImage,
  ocrRunForImage,
  ocrRunForNote,
  searchNotesV2,
} from "./api";

vi.mock("@tauri-apps/api/core", () => ({
  invoke: vi.fn(),
}));

const mockedInvoke = vi.mocked(invoke);

describe("v5.0 Stage D2 OCR & Search v2 API", () => {
  beforeEach(() => {
    mockedInvoke.mockReset();
  });

  it("invokes notes_search_v2 and all OCR commands with exact payload keys", async () => {
    mockedInvoke.mockResolvedValue([]);
    await searchNotesV2({ query: "发票 has:ocr", scope: "public" });
    expect(mockedInvoke).toHaveBeenCalledWith("notes_search_v2", {
      request: { query: "发票 has:ocr", scope: "public" },
    });

    await ocrGetForImage("/attachments/abc.png");
    expect(mockedInvoke).toHaveBeenCalledWith("ocr_get_for_image", {
      mediaRef: "/attachments/abc.png",
    });

    await ocrRunForImage("/attachments/abc.png", true);
    expect(mockedInvoke).toHaveBeenCalledWith("ocr_run_for_image", {
      mediaRef: "/attachments/abc.png",
      force: true,
    });

    await ocrRunForNote("note-1", false);
    expect(mockedInvoke).toHaveBeenCalledWith("ocr_run_for_note", {
      noteId: "note-1",
      force: false,
    });

    await ocrBackfillStatus();
    expect(mockedInvoke).toHaveBeenCalledWith("ocr_backfill_status");
  });

  it("localizes ocrLanguagePackMissing errors cleanly", () => {
    const msg = getErrorMessage({
      code: "ocrLanguagePackMissing",
      message: "raw missing",
    });
    expect(msg).toContain("OCR");
  });
});
