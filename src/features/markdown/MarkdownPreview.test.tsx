import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, test, vi } from "vitest";
import { MarkdownPreview } from "./MarkdownPreview";

vi.mock("@tauri-apps/plugin-opener", () => ({
  openUrl: vi.fn(),
}));
vi.mock("@tauri-apps/api/core", () => ({
  convertFileSrc: (path: string) => `asset://${path}`,
}));

describe("MarkdownPreview", () => {
  test("marks rendered Markdown content as selectable", () => {
    const markup = renderToStaticMarkup(<MarkdownPreview content="# 花笺\n\n正文" />);

    expect(markup).toContain("markdown-selectable");
    expect(markup).toContain("<h1");
    expect(markup).toContain("花笺");
    expect(markup).toContain("正文");
  });

  test("renders legacy HTML image tags as real images instead of literal code", () => {
    const content =
      '<img src="images/_shared/a.png" data-floral-image="images/_shared/a.png" style="width:240px">';
    const markup = renderToStaticMarkup(
      <MarkdownPreview content={content} renderHtml imageBaseDir="/notes" />,
    );

    expect(markup).not.toContain("&lt;img");
    expect(markup).toContain("<img");
    expect(markup).toContain("asset:///notes/images/_shared/a.png");
  });

  test("renders local images surrounded by legacy HTML when they are isolated paragraphs", () => {
    // 旧笔记把图片夹在 <div> 里。迁移时必须把 ![]() 拆成独立段落，
    // 否则 CommonMark 把整行当 HTML 块，图片引用会退化成纯文本。
    const content = "<div>有效区间</div>\n\n![](images/_shared/a.png)\n\n<div>尾</div>";
    const markup = renderToStaticMarkup(
      <MarkdownPreview content={content} renderHtml imageBaseDir="/notes" />,
    );

    expect(markup).toContain("<div>有效区间</div>");
    expect(markup).toContain("<img");
    expect(markup).toContain("asset:///notes/images/_shared/a.png");
    expect(markup).not.toContain("![](images/_shared/a.png)");
  });

  test("keeps inline data URIs on image src", () => {
    const data = "data:image/png;base64,AAAA";
    const markup = renderToStaticMarkup(
      <MarkdownPreview content={`![](${data})`} renderHtml imageBaseDir="/notes" />,
    );

    expect(markup).toContain(data);
  });

  test("keeps code block controls outside the horizontally scrollable pre", () => {
    const markup = renderToStaticMarkup(
      <MarkdownPreview content={"```text\nvery long code line\n```"} />,
    );

    const preCloseIndex = markup.indexOf("</pre>");
    const buttonIndex = markup.indexOf("<button");

    expect(markup).toContain("markdown-code-block");
    expect(markup).toContain("markdown-code-scroll");
    expect(preCloseIndex).toBeGreaterThan(-1);
    expect(buttonIndex).toBeGreaterThan(preCloseIndex);
  });

  test("preserves single line breaks inside paragraphs as <br/> while keeping alerts intact", () => {
    const content = "1.第一行\n2.第二行\n3.第三行\n\n> [!NOTE]\n> 提示行1\n> 提示行2";
    const markup = renderToStaticMarkup(<MarkdownPreview content={content} />);

    expect(markup).toMatch(/1\.第一行<br\/>\s*2\.第二行<br\/>\s*3\.第三行/);
    expect(markup).toContain("markdown-alert-note");
    expect(markup).toMatch(/提示行1<br\/>\s*提示行2/);
  });

  test("renders default images adaptively and preserves custom percentage width after sanitize", () => {
    const defaultMarkup = renderToStaticMarkup(
      <MarkdownPreview content="![](images/n1/a.png)" imageBaseDir="/notes" />,
    );
    expect(defaultMarkup).toContain("max-w-full");
    expect(defaultMarkup).toContain("max-h-[62vh]");
    expect(defaultMarkup).not.toContain("w-[50%]");

    const resizedMarkup = renderToStaticMarkup(
      <MarkdownPreview
        content='<img src="images/n1/a.png" data-floral-image="images/n1/a.png" width="72%" />'
        renderHtml
        imageBaseDir="/notes"
      />,
    );
    expect(resizedMarkup).toContain('width="72%"');
    expect(resizedMarkup).toContain("width:72%");
    expect(resizedMarkup).toContain("asset:///notes/images/n1/a.png");
  });

  test("renders task list checkboxes with aligned task list classes", () => {
    const markup = renderToStaticMarkup(
      <MarkdownPreview content={"- [ ] 待办事项\n- [x] 已完成事项"} />,
    );
    expect(markup).toContain("floral-task-list");
    expect(markup).toContain("floral-task-item");
    expect(markup).toContain("floral-task-checkbox");
  });

  test("omits ghost <br/> adjacent to Markdown images while preserving text line breaks", () => {
    const afterImg = renderToStaticMarkup(
      <MarkdownPreview content={"![](images/n1/a.png)\n图片说明"} imageBaseDir="/notes" />,
    );
    expect(afterImg).not.toContain("<br/>");
    expect(afterImg).toContain("图片说明");
    expect(afterImg).toMatch(/<img[^>]*\/>图片说明/);

    const beforeImg = renderToStaticMarkup(
      <MarkdownPreview content={"上文说明\n![](images/n1/a.png)"} imageBaseDir="/notes" />,
    );
    expect(beforeImg).not.toContain("<br/>");
    expect(beforeImg).toMatch(/上文说明<img/);

    const mixed = renderToStaticMarkup(
      <MarkdownPreview
        content={"上文\n![](images/n1/a.png)\n第一行\n第二行"}
        imageBaseDir="/notes"
      />,
    );
    expect(mixed).toMatch(/上文<img/);
    expect(mixed).toMatch(/<img[^>]*\/>第一行<br\/>\s*第二行/);
    expect(mixed.match(/<br\/>/g)).toHaveLength(1);

    const twoImgs = renderToStaticMarkup(
      <MarkdownPreview
        content={"![](images/n1/a.png)\n![](images/n1/b.png)"}
        imageBaseDir="/notes"
      />,
    );
    expect(twoImgs).not.toContain("<br/>");

    const linkedImg = renderToStaticMarkup(
      <MarkdownPreview
        content={"[![](images/n1/a.png)](https://example.com)\n带链接图注"}
        imageBaseDir="/notes"
      />,
    );
    expect(linkedImg).not.toContain("<br/>");
    expect(linkedImg).toMatch(/<\/a>带链接图注/);
  });

  test("omits ghost <br/> adjacent to HTML <img> and <audio> when renderHtml is enabled", () => {
    const htmlImg = renderToStaticMarkup(
      <MarkdownPreview
        content={
          '上文\n<img src="images/n1/a.png" data-floral-image="images/n1/a.png" width="72%" />\n下文'
        }
        renderHtml
        imageBaseDir="/notes"
      />,
    );
    expect(htmlImg).not.toContain("<br/>");
    expect(htmlImg).toContain('width="72%"');
    expect(htmlImg).toMatch(/上文<img[^>]*\/>下文/);

    const htmlAudio = renderToStaticMarkup(
      <MarkdownPreview
        content={'上文\n<audio src="audio/n1/1.webm" controls></audio>\n下文'}
        renderHtml
        imageBaseDir="/notes"
      />,
    );
    expect(htmlAudio).not.toContain("<br/>");
    expect(htmlAudio).toContain("上文");
    expect(htmlAudio).toContain("下文");
  });

  test("preserves explicit <br/>, extra hard breaks, blank-line paragraphs, and alerts around images", () => {
    const explicitBr = renderToStaticMarkup(
      <MarkdownPreview
        content={"![](images/n1/a.png)<br />显式换行"}
        renderHtml
        imageBaseDir="/notes"
      />,
    );
    expect(explicitBr).toContain("<br/>");
    expect(explicitBr).toContain("显式换行");

    const doubleHardBreak = renderToStaticMarkup(
      <MarkdownPreview content={"![](images/n1/a.png)\\\n\\\n两行硬断"} imageBaseDir="/notes" />,
    );
    expect(doubleHardBreak.match(/<br\/>/g)).toHaveLength(1);
    expect(doubleHardBreak).toContain("两行硬断");

    const separateParagraphs = renderToStaticMarkup(
      <MarkdownPreview content={"![](images/n1/a.png)\n\n下一段正文"} imageBaseDir="/notes" />,
    );
    expect(separateParagraphs.match(/<p\b/g)).toHaveLength(2);
    expect(separateParagraphs).not.toContain("<br/>");

    const alertWithImg = renderToStaticMarkup(
      <MarkdownPreview
        content={"> [!NOTE]\n> 提示行1\n> ![](images/n1/a.png)\n> 提示行2"}
        imageBaseDir="/notes"
      />,
    );
    expect(alertWithImg).toContain("markdown-alert-note");
    expect(alertWithImg).not.toContain("<br/>");
    expect(alertWithImg).toMatch(/提示行1<img[^>]*\/>提示行2/);
  });

  test("renders bare and image-adjacent task list items as checkboxes instead of literal [ ]", () => {
    const cases = [
      "- [ ] ![](images/n1/a.png)",
      "- [ ] \n![](images/n1/a.png)",
      "- [ ]\n![](images/n1/a.png)",
      "- [ ]\n\n![](images/n1/a.png)",
      "- [ ]![](images/n1/a.png)",
    ];
    for (const content of cases) {
      const markup = renderToStaticMarkup(
        <MarkdownPreview content={content} imageBaseDir="/notes" />,
      );
      expect(markup, content).toContain("floral-task-checkbox");
      expect(markup, content).not.toContain("[ ]");
      expect(markup, content).toContain("<img");
    }
  });
});
