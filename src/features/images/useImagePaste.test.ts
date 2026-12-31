import { describe, expect, test, vi } from "vitest";
import { extractClipboardImageFiles, insertTextAtCursor } from "./useImagePaste";

function mockDataTransfer(options: {
  items?: Array<{ kind: string; file: File | null }>;
  files?: File[];
  html?: string;
}): DataTransfer {
  const itemList = (options.items ?? []).map((entry) => ({
    kind: entry.kind,
    getAsFile: () => entry.file,
  }));
  const fileList = options.files ?? [];
  return {
    items: itemList as unknown as DataTransferItemList,
    files: fileList as unknown as FileList,
    getData: (type: string) => (type === "text/html" ? (options.html ?? "") : ""),
  } as unknown as DataTransfer;
}

describe("extractClipboardImageFiles", () => {
  test("does not duplicate clipboard image when Chromium provides both items and files with different lastModified", () => {
    const payload = new Uint8Array([137, 80, 78, 71, 13, 10, 26, 10]);
    const itemFile = new File([payload], "image.png", {
      type: "image/png",
      lastModified: 1_700_000_000_001,
    });
    const listFile = new File([payload], "image.png", {
      type: "image/png",
      lastModified: 1_700_000_000_005,
    });

    const dt = mockDataTransfer({
      items: [{ kind: "file", file: itemFile }],
      files: [listFile],
    });

    const extracted = extractClipboardImageFiles(dt);
    expect(extracted).toHaveLength(1);
    expect(extracted[0].name).toBe("image.png");
  });

  test("falls back to dataTransfer.files when items is empty", () => {
    const payload = new Uint8Array([1, 2, 3, 4]);
    const file = new File([payload], "shot.jpg", { type: "image/jpeg" });
    const dt = mockDataTransfer({ items: [], files: [file] });

    const extracted = extractClipboardImageFiles(dt);
    expect(extracted).toHaveLength(1);
    expect(extracted[0].name).toBe("shot.jpg");
  });

  test("preserves multiple distinct dragged image files", () => {
    const a = new File([new Uint8Array([1, 2])], "a.png", { type: "image/png" });
    const b = new File([new Uint8Array([3, 4, 5])], "b.png", { type: "image/png" });
    const dt = mockDataTransfer({
      items: [
        { kind: "file", file: a },
        { kind: "file", file: b },
      ],
      files: [a, b],
    });

    const extracted = extractClipboardImageFiles(dt);
    expect(extracted.map((f) => f.name)).toEqual(["a.png", "b.png"]);
  });
});

describe("insertTextAtCursor", () => {
  function mockTextarea(value: string, start: number, end = start): HTMLTextAreaElement {
    const el = {
      value,
      selectionStart: start,
      selectionEnd: end,
      focus: vi.fn(),
      setSelectionRange: vi.fn((s: number, e: number) => {
        el.selectionStart = s;
        el.selectionEnd = e;
      }),
    };
    return el as unknown as HTMLTextAreaElement;
  }

  test("keeps image markdown on the same line after a bare task prefix", () => {
    let content = "";
    const withSpace = mockTextarea("- [ ] ", 6);
    insertTextAtCursor(withSpace, (v) => (content = v), "![](images/n1/a.png)");
    expect(content).toBe("- [ ] ![](images/n1/a.png)\n");

    const withoutSpace = mockTextarea("- [ ]", 5);
    insertTextAtCursor(withoutSpace, (v) => (content = v), "![](images/n1/a.png)");
    expect(content).toBe("- [ ] ![](images/n1/a.png)\n");

    const quotedTask = mockTextarea("> - [x] ", 8);
    insertTextAtCursor(quotedTask, (v) => (content = v), "![](images/n1/a.png)");
    expect(content).toBe("> - [x] ![](images/n1/a.png)\n");
  });

  test("still inserts a leading newline after regular text", () => {
    let content = "";
    const textarea = mockTextarea("正文说明", 4);
    insertTextAtCursor(textarea, (v) => (content = v), "![](images/n1/a.png)");
    expect(content).toBe("正文说明\n![](images/n1/a.png)\n");
  });
});
