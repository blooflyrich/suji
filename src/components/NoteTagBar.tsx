import { memo, useEffect, useMemo, useRef, useState } from "react";
import { createPortal } from "react-dom";
import {
  STARTER_TAG_SUGGESTIONS,
  getTagStyleVars,
  normalizeTagList,
  normalizeTagName,
  type TagStat,
} from "../features/tags/tagUtils";

interface NoteTagBarProps {
  tags: string[];
  allTagStats: TagStat[];
  disabled?: boolean;
  onChangeTags: (nextTags: string[]) => void;
  onClickTag?: (tag: string) => void;
}

/**
 * v1.9.0 笔记标题区下方「极简东方印签条」：
 * - 展示当前笔记全部印签胶囊（点击标签名直接跳转瀑布流/列表筛选，点 × 即刻移除）；
 * - 点「+ 标签」展开内联输入 + Portal 视口防裁联想菜单，支持历史标签补全、层级标签 `A/B` 与新手推荐印签。
 */
export const NoteTagBar = memo(function NoteTagBar({
  tags,
  allTagStats,
  disabled = false,
  onChangeTags,
  onClickTag,
}: NoteTagBarProps) {
  const [editing, setEditing] = useState(false);
  const [draft, setDraft] = useState("");
  const [activeIndex, setActiveIndex] = useState(0);
  const [menuPos, setMenuPos] = useState<{ left: number; top: number } | null>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const anchorRef = useRef<HTMLDivElement>(null);

  const normalizedCurrent = useMemo(() => normalizeTagList(tags), [tags]);
  const currentSet = useMemo(
    () => new Set(normalizedCurrent.map((t) => t.toLowerCase())),
    [normalizedCurrent],
  );

  const cleanDraft = normalizeTagName(draft);

  const suggestions = useMemo(() => {
    const q = cleanDraft.toLowerCase();
    const fromNotebook = allTagStats
      .filter((s) => !currentSet.has(s.tag.toLowerCase()))
      .filter((s) => !q || s.tag.toLowerCase().includes(q))
      .slice(0, 8)
      .map((s) => ({ tag: s.tag, count: s.count, isNew: false, isStarter: false }));

    const exactExists =
      Boolean(cleanDraft) &&
      (currentSet.has(q) || fromNotebook.some((item) => item.tag.toLowerCase() === q));

    const items: Array<{ tag: string; count?: number; isNew: boolean; isStarter: boolean }> = [];
    if (cleanDraft && !exactExists) {
      items.push({ tag: cleanDraft, isNew: true, isStarter: false });
    }
    items.push(...fromNotebook);

    if (!q && items.length < 4) {
      const usedKeys = new Set([...currentSet, ...items.map((item) => item.tag.toLowerCase())]);
      for (const starter of STARTER_TAG_SUGGESTIONS) {
        if (usedKeys.has(starter.toLowerCase())) continue;
        items.push({ tag: starter, isNew: false, isStarter: true });
        if (items.length >= 6) break;
      }
    }
    return items;
  }, [allTagStats, cleanDraft, currentSet]);

  useEffect(() => {
    setActiveIndex(0);
  }, [draft, editing]);

  useEffect(() => {
    if (!editing) {
      setMenuPos(null);
      return;
    }
    const updatePos = () => {
      const rect = anchorRef.current?.getBoundingClientRect();
      if (!rect) return;
      const menuW = 224;
      const left = Math.max(10, Math.min(rect.left, window.innerWidth - menuW - 10));
      const top = Math.max(8, Math.min(rect.bottom + 6, window.innerHeight - 220));
      setMenuPos({ left, top });
    };
    let rafId = 0;
    const scheduleUpdatePos = () => {
      if (rafId) return;
      rafId = requestAnimationFrame(() => {
        rafId = 0;
        updatePos();
      });
    };
    updatePos();
    const focusRafId = requestAnimationFrame(() => inputRef.current?.focus());
    const dismissFloating = () => {
      inputRef.current?.blur();
      setEditing(false);
      setDraft("");
    };
    window.addEventListener("resize", scheduleUpdatePos, { passive: true });
    window.addEventListener("scroll", scheduleUpdatePos, { capture: true, passive: true });
    window.addEventListener("suji-dismiss-floating-menus", dismissFloating);
    return () => {
      if (rafId) cancelAnimationFrame(rafId);
      cancelAnimationFrame(focusRafId);
      window.removeEventListener("resize", scheduleUpdatePos);
      window.removeEventListener("scroll", scheduleUpdatePos, true);
      window.removeEventListener("suji-dismiss-floating-menus", dismissFloating);
    };
  }, [editing]);

  const addTag = (raw: string) => {
    const clean = normalizeTagName(raw);
    if (!clean) return;
    const next = normalizeTagList([...normalizedCurrent, clean]);
    if (next.length !== normalizedCurrent.length) {
      onChangeTags(next);
    }
    // v3.2.1：选好或回车确认印签后自动收起弹出面板，需再加标签时主动点击「+ 标签」
    setDraft("");
    setEditing(false);
    inputRef.current?.blur();
  };

  const removeTag = (target: string) => {
    const key = target.toLowerCase();
    onChangeTags(normalizedCurrent.filter((t) => t.toLowerCase() !== key));
  };

  return (
    <div className="flex flex-wrap items-center gap-1.5 mt-2 min-h-[24px]">
      {normalizedCurrent.map((tag) => (
        <span
          key={tag}
          style={getTagStyleVars(tag)}
          className="floral-tag-pill group inline-flex items-center gap-1 h-[24px] pl-2.5 pr-1 rounded-full text-[11px] font-body transition-all duration-150"
        >
          <button
            type="button"
            onClick={() => onClickTag?.(tag)}
            title={`按印签 #${tag} 筛选笔记`}
            className="inline-flex items-center gap-1 cursor-pointer hover:opacity-85"
          >
            <span className="floral-tag-dot w-1.5 h-1.5 rounded-full shrink-0" />
            <span className="max-w-[130px] truncate">{tag}</span>
          </button>
          {!disabled && (
            <button
              type="button"
              onClick={(e) => {
                e.stopPropagation();
                removeTag(tag);
              }}
              aria-label={`移除标签 ${tag}`}
              title={`移除 #${tag}`}
              className="w-[18px] h-[18px] rounded-full inline-flex items-center justify-center opacity-65 hover:opacity-100 hover:bg-black/10 active:scale-90 transition-all cursor-pointer shrink-0"
            >
              <svg
                width="9"
                height="9"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                strokeWidth="2.8"
                strokeLinecap="round"
              >
                <line x1="18" y1="6" x2="6" y2="18" />
                <line x1="6" y1="6" x2="18" y2="18" />
              </svg>
            </button>
          )}
        </span>
      ))}

      {!disabled && (
        <div ref={anchorRef} className="relative inline-flex items-center">
          {editing ? (
            <div className="inline-flex items-center gap-1 h-[22px] px-2 rounded-full bg-paper-warm/90 border border-bamboo/45 shadow-[0_1px_6px_var(--color-shadow)]">
              <span className="text-[10.5px] font-mono text-bamboo/80">#</span>
              <input
                ref={inputRef}
                type="text"
                value={draft}
                onChange={(e) => {
                  const val = e.target.value;
                  if (val.endsWith(",") || val.endsWith("，")) {
                    addTag(val.slice(0, -1));
                    return;
                  }
                  setDraft(val);
                }}
                onKeyDown={(e) => {
                  if (e.key === "Escape") {
                    e.preventDefault();
                    setDraft("");
                    setEditing(false);
                    return;
                  }
                  if (e.key === "ArrowDown" && suggestions.length > 0) {
                    e.preventDefault();
                    setActiveIndex((i) => (i + 1) % suggestions.length);
                    return;
                  }
                  if (e.key === "ArrowUp" && suggestions.length > 0) {
                    e.preventDefault();
                    setActiveIndex((i) => (i - 1 + suggestions.length) % suggestions.length);
                    return;
                  }
                  if (e.key === "Enter" || e.key === "Tab") {
                    e.preventDefault();
                    const picked = suggestions[activeIndex];
                    if (picked && (cleanDraft || e.key === "Enter")) {
                      addTag(picked.tag);
                    } else if (cleanDraft) {
                      addTag(cleanDraft);
                    } else {
                      setEditing(false);
                    }
                    return;
                  }
                  if (e.key === "Backspace" && !draft && normalizedCurrent.length > 0) {
                    removeTag(normalizedCurrent[normalizedCurrent.length - 1]);
                  }
                }}
                onBlur={() => {
                  if (cleanDraft) {
                    addTag(cleanDraft);
                  }
                  setEditing(false);
                }}
                placeholder="标签名（A/B 可建层级）"
                className="w-28 bg-transparent text-[11px] font-body text-ink placeholder:text-ink-ghost/60 outline-none"
              />
            </div>
          ) : (
            <button
              type="button"
              onClick={() => setEditing(true)}
              title="添加印签（也支持在正文直接输入 #标签 自动识别）"
              className="inline-flex items-center gap-1 h-[22px] px-2 rounded-full border border-dashed border-paper-deep/75 text-[10.5px] font-body text-ink-ghost hover:text-bamboo hover:border-bamboo/45 hover:bg-bamboo-mist/40 transition-all cursor-pointer"
            >
              <span className="font-mono text-[11px] leading-none">+</span>
              <span>{normalizedCurrent.length === 0 ? "添加印签" : "标签"}</span>
            </button>
          )}
        </div>
      )}

      {editing && menuPos && suggestions.length > 0
        ? createPortal(
            <div
              style={{ left: `${menuPos.left}px`, top: `${menuPos.top}px` }}
              onPointerDown={(e) => e.preventDefault()}
              onMouseDown={(e) => e.preventDefault()}
              className="fixed z-[180] w-56 max-h-56 overflow-y-auto rounded-xl bg-paper/98 backdrop-blur-md border border-paper-deep/70 shadow-[0_12px_32px_var(--color-shadow)] p-1.5 animate-menu-enter"
            >
              <div className="px-2 py-1 text-[9.5px] font-mono text-ink-ghost flex items-center justify-between">
                <span>选择或创建印签</span>
                <span className="opacity-70">Enter 确认</span>
              </div>
              {suggestions.map((item, idx) => (
                <button
                  key={`${item.tag}-${item.isNew ? "new" : "old"}`}
                  type="button"
                  onMouseEnter={() => setActiveIndex(idx)}
                  onPointerDown={(e) => {
                    e.preventDefault();
                    addTag(item.tag);
                  }}
                  style={getTagStyleVars(item.tag)}
                  className={`floral-tag-pill border-transparent! bg-transparent! w-full flex items-center justify-between gap-2 px-2 py-1.5 rounded-lg text-[11.5px] font-body transition-colors cursor-pointer text-left ${
                    idx === activeIndex
                      ? "!bg-bamboo-mist/75 !text-ink"
                      : "!text-ink-soft hover:!bg-paper-warm/80"
                  }`}
                >
                  <span className="inline-flex items-center gap-1.5 min-w-0">
                    <span className="floral-tag-dot w-2 h-2 rounded-full shrink-0" />
                    <span className="truncate">
                      {item.isNew ? `创建 #${item.tag}` : `#${item.tag}`}
                    </span>
                  </span>
                  {item.isNew ? (
                    <span className="inline-flex items-center leading-none text-[9.5px] px-1.5 py-[2px] rounded bg-bamboo/12 text-bamboo shrink-0">
                      新建
                    </span>
                  ) : item.isStarter ? (
                    <span className="text-[9.5px] text-ink-ghost shrink-0">推荐</span>
                  ) : (
                    <span className="text-[10px] font-mono tabular-nums text-ink-ghost shrink-0">
                      {item.count}
                    </span>
                  )}
                </button>
              ))}
            </div>,
            document.body,
          )
        : null}
    </div>
  );
});
