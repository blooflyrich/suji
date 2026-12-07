import { describe, expect, it } from "vitest";
import {
  buildCategoryTree,
  buildPreview,
  categoryAncestors,
  countNoteChars,
  displayPreview,
  extractAllImageSrcs,
  extractFirstImageSrc,
  filterNotes,
  filterNotesByCategory,
  flattenCategoryTree,
  getDisplayTitle,
  groupNotesByCategory,
  isLeadingCoverInContent,
  isTallPortraitAspect,
  metadataFromNote,
  shouldShowNoteCover,
} from "./noteUtils";
import type { Note, NoteMetadata } from "./types";

const notes: NoteMetadata[] = [
  {
    id: "1",
    title: "读书笔记",
    fileName: "1.md",
    category: "",
    createdAt: "2026-04-28T01:00:00Z",
    updatedAt: "2026-04-28T01:00:00Z",
    wordCount: 20,
    preview: "关于月亮与六便士",
  },
  {
    id: "2",
    title: "",
    fileName: "2.md",
    category: "日常",
    createdAt: "2026-04-28T02:00:00Z",
    updatedAt: "2026-04-28T02:00:00Z",
    wordCount: 12,
    preview: "周末采购清单",
  },
];

describe("note utilities", () => {
  it("uses title, preview, then untitled fallback for display title", () => {
    expect(getDisplayTitle(notes[0])).toBe("读书笔记");
    expect(getDisplayTitle(notes[1])).toBe("周末采购清单");
    expect(getDisplayTitle({ ...notes[1], preview: "" })).toBe("无标题笔记");
  });

  it("builds compact previews and counts non-whitespace characters", () => {
    const content = "# 标题\n\n正文 第一行\n第二行";

    expect(buildPreview(content)).toBe("# 标题 正文 第一行 第二行");
    expect(countNoteChars(content)).toBe(11);
  });

  it("keeps image placeholders instead of markdown code in previews", () => {
    const content = "![](images/90fdce1d-16d4-48f2-8ec4-8e536a3ac726/ae14119e.png)\n\n哈哈哈哈哈";

    expect(buildPreview(content)).toBe("[图片] 哈哈哈哈哈");
    expect(buildPreview('<p>正文</p><img src="images/a.png">尾部')).toBe("正文尾部");
    expect(displayPreview("![](images/a.png) 哈哈哈哈哈")).toBe("[图片] 哈哈哈哈哈");
    expect(displayPreview("![](images/90fdce1d-16d4-48f2-8ec4")).toBe("[图片]");
    expect(displayPreview("<p>正文</p>")).toBe("正文");
    expect(getDisplayTitle({ title: "", preview: "![](images/a.png) 标题" })).toBe("[图片] 标题");
  });

  it("does not turn [图片] back into code when a note is opened", () => {
    const note: Note = {
      id: "90fdce1d-16d4-48f2-8ec4-8e536a3ac726",
      title: "同步笔记111",
      fileName: "90fdce1d.md",
      category: "",
      createdAt: "2026-11-20T13:23:27.742Z",
      updatedAt: "2026-11-21T14:11:36.835Z",
      wordCount: 94,
      content: "![](images/90fdce1d-16d4-48f2-8ec4-8e536a3ac726/ae14119e.png)\n\n哈哈哈哈哈",
    };

    const metadata = metadataFromNote(note);
    expect(metadata.preview).toBe("[图片] 哈哈哈哈哈");
    expect(displayPreview(metadata.preview)).toBe("[图片] 哈哈哈哈哈");
  });

  it("filters notes by title, preview, category, multi-term, or file name without case sensitivity", () => {
    expect(filterNotes(notes, "读书").map((note) => note.id)).toEqual(["1"]);
    expect(filterNotes(notes, "采购").map((note) => note.id)).toEqual(["2"]);
    expect(filterNotes(notes, "日常").map((note) => note.id)).toEqual(["2"]);
    expect(filterNotes(notes, "日常 清单").map((note) => note.id)).toEqual(["2"]);
    expect(filterNotes(notes, "2.MD").map((note) => note.id)).toEqual(["2"]);
    expect(filterNotes(notes, "   ").map((note) => note.id)).toEqual(["1", "2"]);
  });

  it("includes empty categories from allCategories list", () => {
    const groups = groupNotesByCategory(notes, ["日常", "工作"]);
    const categoryNames = groups.map((g) => g.category);
    expect(categoryNames).toContain("工作");
    const workGroup = groups.find((g) => g.category === "工作");
    expect(workGroup?.notes).toEqual([]);
  });
});

describe("v1.3.0 多级分类", () => {
  const treeNotes: NoteMetadata[] = [
    { ...notes[0], id: "a", category: "交易笔记/Brahim/基础课程" },
    { ...notes[0], id: "b", category: "交易笔记/Brahim/基础课程" },
    { ...notes[0], id: "c", category: "交易笔记/Brahim/高级课程" },
    { ...notes[0], id: "d", category: "" },
  ];

  it("把 A/B/C 路径拆成三层并累计子分类笔记数", () => {
    const roots = buildCategoryTree(treeNotes, ["交易笔记/Brahim/基础课程"]);
    expect(roots).toHaveLength(1);
    expect(roots[0].name).toBe("交易笔记");
    expect(roots[0].totalCount).toBe(3);
    const brahim = roots[0].children[0];
    expect(brahim.name).toBe("Brahim");
    expect(brahim.depth).toBe(1);
    expect(brahim.totalCount).toBe(3);
    expect(brahim.children.map((n) => [n.name, n.totalCount])).toEqual([
      ["基础课程", 2],
      ["高级课程", 1],
    ]);
  });

  it("选中父分类时包含所有子分类，空分类表示全部", () => {
    expect(filterNotesByCategory(treeNotes, "").map((n) => n.id)).toEqual(["a", "b", "c", "d"]);
    expect(filterNotesByCategory(treeNotes, "交易笔记").map((n) => n.id)).toEqual(["a", "b", "c"]);
    expect(filterNotesByCategory(treeNotes, "交易笔记/Brahim/基础课程").map((n) => n.id)).toEqual([
      "a",
      "b",
    ]);
  });

  it("不会把同名前缀的兄弟分类误当成子分类", () => {
    const list = [
      { ...notes[0], id: "x", category: "工作" },
      { ...notes[0], id: "y", category: "工作备份" },
    ];
    expect(filterNotesByCategory(list, "工作").map((n) => n.id)).toEqual(["x"]);
  });

  it("展平分类树与拆解祖先路径保持层级顺序", () => {
    const roots = buildCategoryTree(treeNotes, ["交易笔记/Brahim/基础课程"]);
    expect(flattenCategoryTree(roots).map((n) => [n.path, n.depth])).toEqual([
      ["交易笔记", 0],
      ["交易笔记/Brahim", 1],
      ["交易笔记/Brahim/基础课程", 2],
      ["交易笔记/Brahim/高级课程", 2],
    ]);
    expect(categoryAncestors("交易笔记/Brahim/基础课程")).toEqual([
      "交易笔记",
      "交易笔记/Brahim",
      "交易笔记/Brahim/基础课程",
    ]);
    expect(categoryAncestors("")).toEqual([]);
  });

  it("extracts ordered image sources from both Markdown and HTML notes", () => {
    const mixed =
      '前文\n![](images/a/1.png)\n<p>中段</p><img src="asset://x" data-floral-src="images/a/2.jpg"><img src="/attachments/hash.webp">';
    expect(extractAllImageSrcs(mixed)).toEqual([
      "images/a/1.png",
      "images/a/2.jpg",
      "/attachments/hash.webp",
    ]);
    expect(extractFirstImageSrc(mixed)).toBe("images/a/1.png");
    expect(extractFirstImageSrc("纯文本无图片")).toBeNull();
  });

  it("hides masked note previews from fallback titles and client-side search, and preserves privacy in metadataFromNote", () => {
    const maskedNote: Note = {
      id: "sec-1",
      title: "",
      fileName: "sec-1.md",
      category: "隐私",
      content: "超级机密恢复码 998877",
      createdAt: "2026-12-01T00:00:00Z",
      updatedAt: "2026-12-01T00:00:00Z",
      wordCount: 12,
      kind: "markdown",
      tags: ["账户"],
      privacy: "masked",
    };
    const meta = metadataFromNote(maskedNote);
    expect(meta.privacy).toBe("masked");
    expect(getDisplayTitle(meta)).toBe("私密笔记");
    // 不能通过正文关键词搜出防窥笔记，但可以通过分类或标签命中
    expect(filterNotes([meta], "998877")).toHaveLength(0);
    expect(filterNotes([meta], "隐私")).toHaveLength(1);
    expect(filterNotes([meta], "#账户")).toHaveLength(1);
  });

  it("evaluates leading cover position and tall portrait aspect consistently with suji-core", () => {
    expect(isLeadingCoverInContent("![](images/n1/a.png)", "笔记")).toBe(true);
    expect(isLeadingCoverInContent("# 日记\n\n![](images/n1/a.png)", "日记")).toBe(true);
    expect(
      isLeadingCoverInContent(
        "- [ ] pc这里为什么是空白的预览图。\n![](images/n1/a.png)",
        "bug-12.7.1",
      ),
    ).toBe(true);
    const trailing = [
      "- [x] 经常性点击清理未使用图片，有20张",
      "- [x] 图片编辑工具底下那一排，第一个【选择】可以固定第一个。",
      "- [x] pc上设置里面增加字体自定义的选项",
      "![](images/n1/trailing.jpg)",
    ].join("\n");
    expect(isLeadingCoverInContent(trailing, "bug-12.6.1")).toBe(false);

    expect(
      shouldShowNoteCover({
        privacy: "",
        coverImage: "images/n1/a.png",
        coverIsLeading: false,
        preview: "[图片]",
      }),
    ).toBe(false);
    expect(
      shouldShowNoteCover({
        privacy: "",
        coverImage: "images/n1/a.png",
        coverIsLeading: null,
        preview: "先写一点短标题 [图片]",
      }),
    ).toBe(true);
    expect(
      shouldShowNoteCover({
        privacy: "masked",
        coverImage: "images/n1/a.png",
        coverIsLeading: true,
        preview: "[图片]",
      }),
    ).toBe(false);

    expect(isTallPortraitAspect(9 / 20)).toBe(true);
    expect(isTallPortraitAspect(4 / 3)).toBe(false);
    expect(isTallPortraitAspect(1)).toBe(false);
    expect(isTallPortraitAspect(null)).toBe(false);
  });
});
