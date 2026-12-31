import {
  createContext,
  memo,
  useContext,
  useState,
  useCallback,
  useMemo,
  useLayoutEffect,
  useRef,
} from "react";
import type { InputHTMLAttributes } from "react";
import { useTranslation } from "react-i18next";
import Markdown, { defaultUrlTransform } from "react-markdown";
import remarkGfm from "remark-gfm";
import remarkMath from "remark-math";
import rehypeKatex from "rehype-katex";
import rehypeRaw from "rehype-raw";
import rehypeSanitize, { defaultSchema } from "rehype-sanitize";
import rehypeSlug from "rehype-slug";
import { openUrl } from "@tauri-apps/plugin-opener";
import { convertFileSrc } from "@tauri-apps/api/core";
import type { Components, ExtraProps } from "react-markdown";
import "katex/dist/katex.min.css";
import remarkAlerts from "./remarkAlerts";
import remarkBareTaskLists from "./remarkBareTaskLists";
import remarkBreaks from "./remarkBreaks";
import rehypeTaskLists from "./rehypeTaskLists";
import { resolveMarkdownImageSrc } from "./imageSrc";
import { parseImageWidthPercent, updateMarkdownImageWidth } from "./imageResize";
import { InlineImageResizeOverlay } from "../../components/InlineImageResizeOverlay";
import { SujiAudioPlayer } from "../../components/SujiAudioPlayer";
import { showToast } from "../../components/Toast";
import { copyImageToClipboard } from "../images/copyImage";
import { getErrorMessage } from "../notes/api";

function CodeBlock({ children, language }: { children: React.ReactNode; language?: string }) {
  const { t } = useTranslation();
  const [copied, setCopied] = useState(false);

  const handleCopy = useCallback(() => {
    const text = extractText(children);
    void navigator.clipboard.writeText(text).then(() => {
      setCopied(true);
      setTimeout(() => setCopied(false), 1500);
    });
  }, [children]);

  return (
    <div className="markdown-code-block my-3 relative group">
      <pre
        className={`markdown-code-scroll m-0 px-4 rounded bg-paper-warm/80 overflow-x-auto ${
          language ? "pt-8 pb-3" : "py-3"
        }`}
      >
        {children}
      </pre>
      {language && (
        <span className="absolute top-2 left-3 text-[10px] font-mono text-ink-faint/70 uppercase tracking-wider select-none">
          {language}
        </span>
      )}
      <button
        type="button"
        onClick={handleCopy}
        className="absolute top-2 right-2 px-1.5 py-0.5 rounded text-[10px] font-mono bg-paper-deep/35 text-ink-faint opacity-100 md:opacity-0 md:group-hover:opacity-100 hover:bg-paper-deep/55 hover:text-ink-soft transition-all cursor-pointer"
      >
        {copied
          ? t("markdown.copied", { defaultValue: "已复制" })
          : t("markdown.copy", { defaultValue: "复制" })}
      </button>
    </div>
  );
}

function extractText(node: React.ReactNode): string {
  if (typeof node === "string") return node;
  if (typeof node === "number") return String(node);
  if (node == null || typeof node === "boolean") return "";
  if (Array.isArray(node)) return node.map(extractText).join("");
  if (typeof node === "object" && "props" in node) {
    return extractText((node as React.ReactElement<{ children?: React.ReactNode }>).props.children);
  }
  return "";
}

interface MarkdownPreviewProps {
  content: string;
  fontSize?: number;
  renderHtml?: boolean;
  imageBaseDir?: string;
  onContentChange?: (content: string) => void;
  /** 点击图片放大查看（灯箱）。src 为正文中的原始引用。 */
  onImageClick?: (src: string, alt: string) => void;
  /** 进入图片标注编辑器。src 为正文中的原始引用。 */
  onImageEdit?: (src: string, alt: string) => void;
  /** 正文（文字）完成首帧后触发，用于撤掉切换笔记遮罩。 */
  onContentReady?: () => void;
}

const TaskListContext = createContext<((offset: number, checked: boolean) => void) | undefined>(
  undefined,
);

const remarkPluginsDefaultWithMath = [
  remarkGfm,
  remarkBareTaskLists,
  remarkMath,
  remarkAlerts,
  [remarkBreaks, { htmlMedia: false }],
] as Parameters<typeof Markdown>[0]["remarkPlugins"];
const remarkPluginsDefaultNoMath = [
  remarkGfm,
  remarkBareTaskLists,
  remarkAlerts,
  [remarkBreaks, { htmlMedia: false }],
] as Parameters<typeof Markdown>[0]["remarkPlugins"];
const remarkPluginsWithHtmlWithMath = [
  remarkGfm,
  remarkBareTaskLists,
  remarkMath,
  remarkAlerts,
  [remarkBreaks, { htmlMedia: true }],
] as Parameters<typeof Markdown>[0]["remarkPlugins"];
const remarkPluginsWithHtmlNoMath = [
  remarkGfm,
  remarkBareTaskLists,
  remarkAlerts,
  [remarkBreaks, { htmlMedia: true }],
] as Parameters<typeof Markdown>[0]["remarkPlugins"];
const sanitizeSchema = {
  ...defaultSchema,
  // v1.2.8：录音在 Markdown 笔记里以 <audio> 标签内联播放。
  tagNames: [
    ...(defaultSchema.tagNames ?? []),
    "mark",
    "center",
    "font",
    "u",
    "abbr",
    "audio",
    "source",
  ],
  attributes: {
    ...defaultSchema.attributes,
    "*": [
      ...(defaultSchema.attributes?.["*"] ?? []),
      "style",
      "className",
      "data-alert-type",
      "dataAlertType",
      // 旧版笔记把图片写成 <img src="images/_shared/..." data-floral-image="...">，
      // 这两个属性要保留，否则 sanitize 会把标签剥成纯文本。
      "data-floral-image",
      "dataFloralImage",
    ],
    font: ["color", "size", "face"],
    abbr: ["title"],
    img: [...(defaultSchema.attributes?.img ?? []), "width", "height"],
    audio: ["src", "controls", "preload", "loop"],
    source: ["src", "type"],
  },
  // 开启「渲染 HTML」时 rehype-sanitize 也会过滤 data:，需一并放行图片协议。
  protocols: {
    ...defaultSchema.protocols,
    // protocols 按「属性名」索引，而不是标签名。
    // asset: 是 Tauri convertFileSrc 生成的本地图片协议，缺了会被 sanitize 清空 src。
    src: [...(defaultSchema.protocols?.src ?? []), "data", "asset"],
  },
};
/**
 * react-markdown 的 defaultUrlTransform 会丢掉 `data:` 协议，导致内联 base64
 * 图片变成 `<img src="">`（用户看到一串代码/破图）。这里放行图片 data URI 与
 * Tauri 的 asset 协议，其余仍走默认白名单，不会放开 javascript: 之类危险链接。
 */
function allowImageUrlTransform(url: string): string {
  const value = url.trim();
  if (/^data:image\//i.test(value)) return value;
  if (/^asset:\/\//i.test(value)) return value;
  return defaultUrlTransform(value);
}

const rehypePluginsDefaultWithMath = [rehypeKatex, rehypeSlug, rehypeTaskLists];
const rehypePluginsDefaultNoMath = [rehypeSlug, rehypeTaskLists];
const rehypePluginsWithHtmlWithMath = [
  rehypeRaw,
  [rehypeSanitize, sanitizeSchema],
  rehypeKatex,
  rehypeSlug,
  rehypeTaskLists,
] as Parameters<typeof Markdown>[0]["rehypePlugins"];
const rehypePluginsWithHtmlNoMath = [
  rehypeRaw,
  [rehypeSanitize, sanitizeSchema],
  rehypeSlug,
  rehypeTaskLists,
] as Parameters<typeof Markdown>[0]["rehypePlugins"];

function AlertIcon({ type }: { type: string }) {
  switch (type) {
    case "note":
      return (
        <svg viewBox="0 0 16 16" fill="currentColor">
          <path d="M0 8a8 8 0 1 1 16 0A8 8 0 0 1 0 8Zm8-6.5a6.5 6.5 0 1 0 0 13 6.5 6.5 0 0 0 0-13ZM6.5 7.75A.75.75 0 0 1 7.25 7h1a.75.75 0 0 1 .75.75v2.75h.25a.75.75 0 0 1 0 1.5h-2a.75.75 0 0 1 0-1.5h.25v-2h-.25a.75.75 0 0 1-.75-.75ZM8 6a1 1 0 1 1 0-2 1 1 0 0 1 0 2Z" />
        </svg>
      );
    case "tip":
      return (
        <svg viewBox="0 0 16 16" fill="currentColor">
          <path d="M8 1.5c-2.363 0-4 1.69-4 3.75 0 .984.424 1.625.984 2.304l.214.253c.223.264.47.556.673.848.284.411.537.896.621 1.49a.75.75 0 0 1-1.484.211c-.04-.282-.163-.547-.37-.847a8.456 8.456 0 0 0-.542-.68c-.084-.1-.173-.205-.268-.32C3.201 7.75 2.5 6.766 2.5 5.25 2.5 2.31 4.863 0 8 0s5.5 2.31 5.5 5.25c0 1.516-.701 2.5-1.328 3.259-.095.115-.184.22-.268.319-.207.245-.383.453-.541.681-.208.3-.33.565-.37.847a.751.751 0 0 1-1.485-.212c.084-.593.337-1.078.621-1.489.203-.292.45-.584.673-.848.075-.088.149-.176.214-.253.56-.679.984-1.32.984-2.304 0-2.06-1.637-3.75-4-3.75ZM5.75 12h4.5a.75.75 0 0 1 0 1.5h-4.5a.75.75 0 0 1 0-1.5ZM6 15.25a.75.75 0 0 1 .75-.75h2.5a.75.75 0 0 1 0 1.5h-2.5a.75.75 0 0 1-.75-.75Z" />
        </svg>
      );
    case "important":
      return (
        <svg viewBox="0 0 16 16" fill="currentColor">
          <path d="M0 1.75C0 .784.784 0 1.75 0h12.5C15.216 0 16 .784 16 1.75v9.5A1.75 1.75 0 0 1 14.25 13H8.06l-2.573 2.573A1.458 1.458 0 0 1 3 14.543V13H1.75A1.75 1.75 0 0 1 0 11.25Zm1.75-.25a.25.25 0 0 0-.25.25v9.5c0 .138.112.25.25.25h2a.75.75 0 0 1 .75.75v2.19l2.72-2.72a.749.749 0 0 1 .53-.22h6.5a.25.25 0 0 0 .25-.25v-9.5a.25.25 0 0 0-.25-.25Zm7 2.25v2.5a.75.75 0 0 1-1.5 0v-2.5a.75.75 0 0 1 1.5 0ZM9 9a1 1 0 1 1-2 0 1 1 0 0 1 2 0Z" />
        </svg>
      );
    case "warning":
      return (
        <svg viewBox="0 0 16 16" fill="currentColor">
          <path d="M6.457 1.047c.659-1.234 2.427-1.234 3.086 0l6.082 11.396A1.75 1.75 0 0 1 14.082 15H1.918a1.75 1.75 0 0 1-1.543-2.557ZM8.22 2.097a.25.25 0 0 0-.44 0L1.698 13.493a.25.25 0 0 0 .22.382h12.164a.25.25 0 0 0 .22-.382Z" />
          <path d="M8.75 5.75a.75.75 0 0 0-1.5 0v2.5a.75.75 0 0 0 1.5 0v-2.5ZM9 11a1 1 0 1 1-2 0 1 1 0 0 1 2 0Z" />
        </svg>
      );
    case "caution":
      return (
        <svg viewBox="0 0 16 16" fill="currentColor">
          <path d="M4.47.22A.749.749 0 0 1 5 0h6c.199 0 .389.079.53.22l4.25 4.25c.141.14.22.331.22.53v6a.749.749 0 0 1-.22.53l-4.25 4.25A.749.749 0 0 1 11 16H5a.749.749 0 0 1-.53-.22L.22 11.53A.749.749 0 0 1 0 11V5c0-.199.079-.389.22-.53Zm.84 1.28L1.5 5.31v5.38l3.81 3.81h5.38l3.81-3.81V5.31L10.69 1.5ZM8 4a.75.75 0 0 1 .75.75v3.5a.75.75 0 0 1-1.5 0v-3.5A.75.75 0 0 1 8 4Zm0 8a1 1 0 1 1 0-2 1 1 0 0 1 0 2Z" />
        </svg>
      );
    default:
      return null;
  }
}

function Blockquote({
  children,
  node,
}: {
  children?: React.ReactNode;
  node?: { properties?: Record<string, unknown> };
}) {
  const { t } = useTranslation();
  const alertType =
    ((node?.properties?.dataAlertType || node?.properties?.["data-alert-type"]) as string) ?? "";
  if (alertType) {
    const alertTitleMap: Record<string, string> = {
      note: t("markdown.alert.note", { defaultValue: "备注" }),
      tip: t("markdown.alert.tip", { defaultValue: "提示" }),
      important: t("markdown.alert.important", { defaultValue: "重要" }),
      warning: t("markdown.alert.warning", { defaultValue: "警告" }),
      caution: t("markdown.alert.caution", { defaultValue: "注意" }),
    };

    return (
      <div className={`markdown-alert markdown-alert-${alertType}`} role="note">
        <p className="markdown-alert-title">
          <AlertIcon type={alertType} />
          {alertTitleMap[alertType] ?? alertType.toUpperCase()}
        </p>
        {children}
      </div>
    );
  }
  return (
    <blockquote className="border-l-2 border-bamboo/40 pl-4 my-3 text-ink-soft/80 italic leading-[1.9]">
      {children}
    </blockquote>
  );
}

const staticComponents: Components = {
  h1: ({ children, id }) => (
    <h1 id={id} className="text-[1.57em] font-display font-bold text-ink mt-6 mb-4 tracking-wide">
      {children}
    </h1>
  ),
  h2: ({ children, id }) => (
    <h2 id={id} className="text-[1.21em] font-display font-bold text-ink mt-7 mb-3 tracking-wide">
      {children}
    </h2>
  ),
  h3: ({ children, id }) => (
    <h3 id={id} className="text-[1.07em] font-display font-bold text-ink mt-5 mb-2 tracking-wide">
      {children}
    </h3>
  ),
  h4: ({ children, id }) => (
    <h4 id={id} className="text-[1em] font-display font-semibold text-ink mt-4 mb-2 tracking-wide">
      {children}
    </h4>
  ),
  p: ({ children }) => <p className="text-ink-soft leading-[1.9]">{children}</p>,
  strong: ({ children }) => <strong className="font-semibold text-ink">{children}</strong>,
  em: ({ children }) => <em className="italic text-bamboo-light">{children}</em>,
  blockquote: Blockquote,
  ul: ({ children, className }) => {
    const isTaskList = className?.includes("contains-task-list");
    return (
      <ul
        className={
          isTaskList
            ? "floral-task-list my-1.5 pl-0 list-none text-ink-soft leading-[1.9] space-y-0.5"
            : "ml-4 text-ink-soft leading-[1.9] list-disc list-outside marker:text-bamboo/40"
        }
      >
        {children}
      </ul>
    );
  },
  ol: ({ children }) => (
    <ol className="ml-4 text-ink-soft leading-[1.9] list-decimal list-outside marker:text-bamboo/50 marker:font-mono marker:text-[0.85em]">
      {children}
    </ol>
  ),
  li: ({ children, className }) => {
    const isTaskItem = className?.includes("task-list-item");
    return (
      <li
        className={
          isTaskItem
            ? "floral-task-item relative pl-[1.65em] text-ink-soft leading-[1.9]"
            : "text-ink-soft leading-[1.9]"
        }
      >
        {children}
      </li>
    );
  },
  hr: () => (
    <hr className="my-6 border-none h-px bg-gradient-to-r from-transparent via-paper-deep to-transparent" />
  ),
  code: ({ className, children }) => {
    const isBlock = className?.startsWith("language-") || String(children).includes("\n");
    if (isBlock) {
      return (
        <code className="text-[0.85em] font-mono text-ink-soft leading-[1.8] whitespace-pre">
          {children}
        </code>
      );
    }
    return (
      <code className="px-1.5 py-0.5 text-[0.85em] font-mono bg-paper-warm rounded text-bamboo">
        {children}
      </code>
    );
  },
  pre: ({ children }) => {
    // Extract language from the <code> element's className
    let language = "";
    if (
      children != null &&
      typeof children === "object" &&
      "props" in (children as React.ReactElement)
    ) {
      const codeProps = (children as React.ReactElement<{ className?: string }>).props;
      const match = codeProps.className?.match(/language-(\S+)/);
      if (match) language = match[1];
    }

    return <CodeBlock language={language}>{children}</CodeBlock>;
  },
  a: ({ href, children }) => (
    <a
      href={href}
      onClick={(e) => {
        e.preventDefault();
        if (!href) return;
        if (/^https?:\/\//i.test(href)) {
          openUrl(href);
        } else if (href.startsWith("#")) {
          const id = decodeURIComponent(href.slice(1));
          document.getElementById(id)?.scrollIntoView({ behavior: "smooth" });
        }
      }}
      className="text-bamboo hover:text-bamboo-light underline underline-offset-2 cursor-pointer"
    >
      {children}
    </a>
  ),
  table: ({ children }) => (
    <div className="my-3 overflow-x-auto">
      <table className="w-full text-[0.93em] border-collapse border border-paper-deep/50">
        {children}
      </table>
    </div>
  ),
  th: ({ children }) => (
    <th className="text-left px-3 py-1.5 border border-paper-deep/40 font-semibold text-ink text-[0.85em] bg-paper-warm/50">
      {children}
    </th>
  ),
  td: ({ children }) => (
    <td className="px-3 py-1.5 border border-paper-deep/35 text-ink-soft">{children}</td>
  ),
  input: TaskCheckbox,
};

function TaskCheckbox({
  node,
  checked,
  ...props
}: InputHTMLAttributes<HTMLInputElement> & ExtraProps) {
  const onToggle = useContext(TaskListContext);
  const offset = node?.properties.dataTaskOffset;
  const interactive = typeof offset === "number" && Boolean(onToggle);
  return (
    <input
      {...props}
      checked={checked ?? false}
      disabled={!interactive}
      aria-label={props["aria-label"] ?? node?.properties.dataTaskLabel?.toString()}
      onChange={(event) => {
        if (typeof offset === "number") onToggle?.(offset, event.target.checked);
      }}
      className="floral-task-checkbox"
    />
  );
}

const MarkdownBody = memo(function MarkdownBody({
  content,
  renderHtml,
  components,
  emptyHint,
}: {
  content: string;
  renderHtml: boolean;
  components: Components;
  emptyHint: string;
}) {
  if (!content.trim()) {
    return <p className="text-ink-ghost leading-[1.9]">{emptyHint}</p>;
  }
  const hasMath = content.includes("$");
  const activeRemarkPlugins = renderHtml
    ? hasMath
      ? remarkPluginsWithHtmlWithMath
      : remarkPluginsWithHtmlNoMath
    : hasMath
      ? remarkPluginsDefaultWithMath
      : remarkPluginsDefaultNoMath;
  const activeRehypePlugins = renderHtml
    ? hasMath
      ? rehypePluginsWithHtmlWithMath
      : rehypePluginsWithHtmlNoMath
    : hasMath
      ? rehypePluginsDefaultWithMath
      : rehypePluginsDefaultNoMath;
  return (
    <Markdown
      remarkPlugins={activeRemarkPlugins}
      rehypePlugins={activeRehypePlugins}
      urlTransform={allowImageUrlTransform}
      components={components}
    >
      {content}
    </Markdown>
  );
});

export const MarkdownPreview = memo(function MarkdownPreview({
  content,
  fontSize = 14,
  renderHtml = false,
  imageBaseDir,
  onContentChange,
  onImageClick,
  onImageEdit,
  onContentReady,
}: MarkdownPreviewProps) {
  const { t } = useTranslation();
  const rootRef = useRef<HTMLDivElement>(null);
  const readyRef = useRef(onContentReady);
  readyRef.current = onContentReady;
  const contentRef = useRef(content);
  contentRef.current = content;
  const onContentChangeRef = useRef(onContentChange);
  onContentChangeRef.current = onContentChange;
  const onImageClickRef = useRef(onImageClick);
  onImageClickRef.current = onImageClick;
  const loadedSrcsRef = useRef<Set<string>>(new Set());
  const aspectRatiosRef = useRef<Map<string, string>>(new Map());

  const [selectedImage, setSelectedImage] = useState<{
    el: HTMLImageElement;
    rawSrc: string;
    alt: string;
    occurrenceIndex: number;
    widthPercent: number | null;
  } | null>(null);
  const selectedImgMetaRef = useRef<{
    rawSrc: string;
    alt: string;
    occurrenceIndex: number;
  } | null>(null);

  const clearSelectedImage = useCallback(() => {
    setSelectedImage((prev) => {
      prev?.el.classList.remove("floral-md-img-selected");
      return null;
    });
    selectedImgMetaRef.current = null;
  }, []);

  // 缩放写回 Markdown 后，若 React 重建了对应 <img> 节点，自动重新绑定选中态，
  // 保证连续点击 + / − 或二次拖拽手柄时浮层稳稳吸附不闪烁。
  useLayoutEffect(() => {
    const meta = selectedImgMetaRef.current;
    const root = rootRef.current;
    if (!meta || !root) return;
    const matching = Array.from(root.querySelectorAll("img[data-floral-raw-src]")).filter(
      (node) => node.getAttribute("data-floral-raw-src") === meta.rawSrc,
    ) as HTMLImageElement[];
    const nextEl = matching[meta.occurrenceIndex];
    if (!nextEl) {
      clearSelectedImage();
      return;
    }
    for (const img of Array.from(root.querySelectorAll("img.floral-md-img-selected"))) {
      if (img !== nextEl) img.classList.remove("floral-md-img-selected");
    }
    nextEl.classList.add("floral-md-img-selected");
    const widthPercent = parseImageWidthPercent(nextEl.getAttribute("width"), nextEl.style);
    setSelectedImage({
      el: nextEl,
      rawSrc: meta.rawSrc,
      alt: meta.alt,
      occurrenceIndex: meta.occurrenceIndex,
      widthPercent,
    });
  }, [content, clearSelectedImage]);

  // v1.3.4：正文渲染完成（首帧）就通知撤挡板，让文字「丝滑」立刻可见。
  // v1.3.3 在这里等全部大图 decode 完成，整屏挡板停留几百毫秒，用户反馈
  // 「打开笔记明显感知加载」「切过去 0.几秒才显示」。图片改由 <img> 自己
  // 在骨架占位里淡入，不再让整屏为一张图陪等。
  useLayoutEffect(() => {
    if (!readyRef.current) return;
    let cancelled = false;
    requestAnimationFrame(() => {
      if (!cancelled) readyRef.current?.();
    });
    return () => {
      cancelled = true;
    };
  }, [content, imageBaseDir]);

  const handleSelectImageEl = useCallback(
    (el: HTMLImageElement, rawSrc: string, alt: string) => {
      const root = rootRef.current;
      if (!root) return;
      const sameSrcImgs = Array.from(root.querySelectorAll("img[data-floral-raw-src]")).filter(
        (node) => node.getAttribute("data-floral-raw-src") === rawSrc,
      ) as HTMLImageElement[];
      const occurrenceIndex = Math.max(0, sameSrcImgs.indexOf(el));

      // 再次点击已选中的图片时直接打开全屏灯箱，兼顾缩放与快看大图
      if (
        selectedImgMetaRef.current &&
        selectedImgMetaRef.current.rawSrc === rawSrc &&
        selectedImgMetaRef.current.occurrenceIndex === occurrenceIndex &&
        el.classList.contains("floral-md-img-selected")
      ) {
        clearSelectedImage();
        onImageClickRef.current?.(rawSrc, alt);
        return;
      }

      for (const prev of Array.from(root.querySelectorAll("img.floral-md-img-selected"))) {
        prev.classList.remove("floral-md-img-selected");
      }
      el.classList.add("floral-md-img-selected");
      selectedImgMetaRef.current = { rawSrc, alt, occurrenceIndex };
      setSelectedImage({
        el,
        rawSrc,
        alt,
        occurrenceIndex,
        widthPercent: parseImageWidthPercent(el.getAttribute("width"), el.style),
      });
    },
    [clearSelectedImage],
  );

  const handleCommitImageWidth = useCallback((nextWidthPercent: number | null) => {
    const meta = selectedImgMetaRef.current;
    const changeFn = onContentChangeRef.current;
    if (!meta || !changeFn) return;
    const nextMd = updateMarkdownImageWidth(
      contentRef.current,
      meta.rawSrc,
      meta.occurrenceIndex,
      nextWidthPercent,
    );
    if (nextMd !== contentRef.current) {
      changeFn(nextMd);
    }
    setSelectedImage((prev) => (prev ? { ...prev, widthPercent: nextWidthPercent } : null));
  }, []);

  const components = useMemo<Components>(
    () => ({
      ...staticComponents,
      // v3.0.0：统一渲染「清透宣纸语音条」，经内存 Blob URL 播放彻底解决卡在 0:00 的问题。
      audio: ({ src }) => (
        <SujiAudioPlayer
          rawSrc={src ?? ""}
          fallbackUrl={resolveMarkdownImageSrc(src, imageBaseDir, convertFileSrc)}
        />
      ),
      source: ({ src, node: _node, ...props }) => (
        <source src={resolveMarkdownImageSrc(src, imageBaseDir, convertFileSrc)} {...props} />
      ),
      img: ({ src, alt, node: _node, width: imgWidth, style: imgStyle, ...props }) => {
        const rawSrc =
          ((props as Record<string, unknown>)["data-floral-image"] as string | undefined) ??
          src ??
          "";
        const resolvedSrc = resolveMarkdownImageSrc(rawSrc, imageBaseDir, convertFileSrc);
        const customPct = parseImageWidthPercent(imgWidth, imgStyle);
        const canInteract = true;

        // v1.3.4 骨架淡入 + v3.0.3：已加载过的图片锁定原始纵横比且不触发过渡动画，
        // 避免调整首图比例时相邻竖图在 Chromium 120 下发生尺寸跳变或闪屏。
        const alreadyLoaded = Boolean(resolvedSrc && loadedSrcsRef.current.has(resolvedSrc));
        const knownAspect = resolvedSrc ? aspectRatiosRef.current.get(resolvedSrc) : undefined;
        const reveal = (el: HTMLImageElement | null) => {
          if (!el) return;
          if (resolvedSrc) {
            loadedSrcsRef.current.add(resolvedSrc);
            if (el.naturalWidth > 0 && el.naturalHeight > 0) {
              const ratio = `${el.naturalWidth} / ${el.naturalHeight}`;
              aspectRatiosRef.current.set(resolvedSrc, ratio);
              if (!el.style.aspectRatio) {
                el.style.aspectRatio = ratio;
              }
            }
          }
          el.style.opacity = "1";
          el.style.minHeight = "";
          el.style.background = "";
        };

        return (
          <img
            src={resolvedSrc}
            data-floral-raw-src={rawSrc}
            alt={alt ?? ""}
            width={customPct !== null ? `${customPct}%` : undefined}
            className={`max-w-full rounded-lg my-2.5 mx-auto block ${
              customPct === null ? "w-auto max-h-[62vh] h-auto object-contain" : "h-auto"
            } ${canInteract ? "cursor-pointer hover:ring-2 hover:ring-bamboo/45" : ""}`}
            title={
              canInteract
                ? t("imageEditor.clickToResizeOrPreview", {
                    defaultValue: "点选等比缩放，再点查看大图",
                  })
                : undefined
            }
            onClick={
              canInteract
                ? (event) => {
                    event.stopPropagation();
                    handleSelectImageEl(event.currentTarget, rawSrc, alt ?? "");
                  }
                : undefined
            }
            onDoubleClick={(event) => {
              if (!onImageClickRef.current) return;
              event.stopPropagation();
              clearSelectedImage();
              onImageClickRef.current(rawSrc, alt ?? "");
            }}
            {...props}
            // 放在 {...props} 之后，确保不被 Markdown 原始属性覆盖；使用 lazy + async 避免长文离屏大图抢占首帧。
            loading="lazy"
            decoding="async"
            style={{
              opacity: alreadyLoaded ? 1 : 0,
              ...(knownAspect ? { aspectRatio: knownAspect } : undefined),
              ...(alreadyLoaded
                ? undefined
                : {
                    minHeight: "96px",
                    background: "rgba(90,125,90,0.06)",
                    transition: "opacity 120ms ease-out",
                  }),
              ...(customPct !== null
                ? { width: `${customPct}%`, maxWidth: "100%", height: "auto", maxHeight: "none" }
                : undefined),
            }}
            ref={(el) => {
              if (el && el.complete && el.naturalWidth > 0) reveal(el);
            }}
            onLoad={(e) => reveal(e.currentTarget)}
            onError={(e) => reveal(e.currentTarget)}
          />
        );
      },
    }),
    [imageBaseDir, handleSelectImageEl, clearSelectedImage, t],
  );
  const handleTaskToggle = useCallback((offset: number, checked: boolean) => {
    const current = contentRef.current;
    const changeFn = onContentChangeRef.current;
    if (!changeFn || !/^[ xX]$/.test(current[offset] ?? "")) return;
    changeFn(current.slice(0, offset) + (checked ? "x" : " ") + current.slice(offset + 1));
  }, []);
  const emptyHint = t("markdown.emptyHint", { defaultValue: "预览区会显示当前笔记内容" });
  const hasContentChange = Boolean(onContentChange);
  return (
    <TaskListContext.Provider value={hasContentChange ? handleTaskToggle : undefined}>
      <div
        ref={rootRef}
        className="font-body markdown-selectable"
        style={{ fontSize: `${fontSize}px` }}
      >
        <MarkdownBody
          content={content}
          renderHtml={renderHtml}
          components={components}
          emptyHint={emptyHint}
        />
      </div>
      <InlineImageResizeOverlay
        imageEl={selectedImage?.el ?? null}
        containerEl={rootRef.current}
        canResize={Boolean(onContentChange)}
        widthPercent={selectedImage?.widthPercent ?? null}
        onCommitWidth={handleCommitImageWidth}
        onCopy={
          selectedImage
            ? async () => {
                try {
                  await copyImageToClipboard({
                    rawSrc: selectedImage.rawSrc,
                    resolvedSrc: selectedImage.el.currentSrc || selectedImage.el.src,
                    imgEl: selectedImage.el,
                  });
                  showToast(t("imageEditor.copied", { defaultValue: "已复制图片" }), "info");
                } catch (err) {
                  showToast(
                    `${t("imageEditor.copyFailed", { defaultValue: "复制图片失败" })}：${getErrorMessage(err)}`,
                    "error",
                  );
                }
              }
            : undefined
        }
        onPreview={
          selectedImage && onImageClick
            ? () => onImageClick(selectedImage.rawSrc, selectedImage.alt)
            : undefined
        }
        onEdit={
          selectedImage && onImageEdit
            ? () => onImageEdit(selectedImage.rawSrc, selectedImage.alt)
            : undefined
        }
        onClose={clearSelectedImage}
      />
    </TaskListContext.Provider>
  );
});
