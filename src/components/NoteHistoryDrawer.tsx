import { listen } from "@tauri-apps/api/event";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { formatByteSize } from "../features/backup/api";
import { copyTextToClipboard } from "../features/mcp/api";
import { getErrorMessage } from "../features/notes/api";
import type { Note } from "../features/notes/types";
import { getNoteSnapshot, listNoteSnapshots, restoreNoteSnapshot } from "../features/snapshots/api";
import {
  computeSnapshotMetaChanges,
  diffLines,
  normalizeSnapshotContentForDisplay,
  snapshotSourceLabelKey,
} from "../features/snapshots/diff";
import type { NoteSnapshot, NoteSnapshotMeta } from "../features/snapshots/types";
import { SlidingButtonGroup } from "./SlidingButtonGroup";
import { showToast } from "./Toast";

type HistoryTabMode = "diff" | "preview";

export interface NoteHistoryDrawerProps {
  open: boolean;
  noteId: string;
  noteTitle: string;
  currentContent: string;
  currentCategory: string;
  currentTags: string[];
  currentKind: string;
  initialSnapshotId?: string | null;
  onBeforeRestore?: () => Promise<void>;
  onRestored: (note: Note) => void;
  onClose: () => void;
  /** 测试注入用初始快照列表/详情；真实运行时通过 IPC 按需读取。 */
  initialSnapshots?: NoteSnapshotMeta[];
  initialSelectedSnapshot?: NoteSnapshot | null;
  initialTab?: HistoryTabMode;
}

function formatSnapshotTime(timestampMs: number): string {
  if (!Number.isFinite(timestampMs) || timestampMs <= 0) return "--";
  const d = new Date(timestampMs);
  if (Number.isNaN(d.getTime())) return "--";
  return d.toLocaleString("zh-CN", {
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
  });
}

export function NoteHistoryDrawer({
  open,
  noteId,
  noteTitle,
  currentContent,
  currentCategory,
  currentTags,
  currentKind,
  initialSnapshotId = null,
  onBeforeRestore,
  onRestored,
  onClose,
  initialSnapshots,
  initialSelectedSnapshot = null,
  initialTab = "diff",
}: NoteHistoryDrawerProps) {
  const { t } = useTranslation();
  const hasSeededInitial = initialSnapshots !== undefined;

  const [snapshots, setSnapshots] = useState<NoteSnapshotMeta[]>(() => initialSnapshots ?? []);
  const [selectedId, setSelectedId] = useState<string | null>(
    () =>
      initialSelectedSnapshot?.snapshotId ??
      initialSnapshotId ??
      initialSnapshots?.[0]?.snapshotId ??
      null,
  );
  const [selectedDetail, setSelectedDetail] = useState<NoteSnapshot | null>(
    () => initialSelectedSnapshot ?? null,
  );
  const [tab, setTab] = useState<HistoryTabMode>(initialTab);
  const [loadingList, setLoadingList] = useState(() => open && !hasSeededInitial);
  const [loadingDetail, setLoadingDetail] = useState(false);
  const [restoring, setRestoring] = useState(false);
  const [confirmRestore, setConfirmRestore] = useState(false);
  const [copiedContent, setCopiedContent] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  const detailSeqRef = useRef(0);

  const loadDetail = useCallback(
    async (targetSnapshotId: string) => {
      const seq = ++detailSeqRef.current;
      setLoadingDetail(true);
      setErrorMsg(null);
      try {
        const detail = await getNoteSnapshot(noteId, targetSnapshotId);
        if (detailSeqRef.current !== seq) return;
        setSelectedDetail(detail);
      } catch (err) {
        if (detailSeqRef.current !== seq) return;
        setSelectedDetail(null);
        setErrorMsg(getErrorMessage(err, t));
      } finally {
        if (detailSeqRef.current === seq) setLoadingDetail(false);
      }
    },
    [noteId, t],
  );

  const reloadList = useCallback(
    async (preferredSnapshotId?: string | null) => {
      setLoadingList(true);
      setErrorMsg(null);
      try {
        const list = await listNoteSnapshots(noteId);
        setSnapshots(list);
        if (list.length === 0) {
          setSelectedId(null);
          setSelectedDetail(null);
          return;
        }
        const targetId =
          (preferredSnapshotId && list.some((s) => s.snapshotId === preferredSnapshotId)
            ? preferredSnapshotId
            : null) ?? list[0].snapshotId;
        setSelectedId(targetId);
        await loadDetail(targetId);
      } catch (err) {
        setErrorMsg(getErrorMessage(err, t));
      } finally {
        setLoadingList(false);
      }
    },
    [loadDetail, noteId, t],
  );

  useEffect(() => {
    if (!open || !noteId || hasSeededInitial) return;
    setConfirmRestore(false);
    void reloadList(initialSnapshotId);
  }, [hasSeededInitial, initialSnapshotId, noteId, open, reloadList]);

  useEffect(() => {
    if (!open || !noteId || hasSeededInitial) return;
    let disposed = false;
    let unlisten: (() => void) | undefined;
    void listen("notes-changed", () => {
      if (disposed) return;
      void listNoteSnapshots(noteId)
        .then((list) => {
          if (!disposed) setSnapshots(list);
        })
        .catch(() => {});
    }).then((fn) => {
      if (disposed) fn();
      else unlisten = fn;
    });
    return () => {
      disposed = true;
      unlisten?.();
    };
  }, [hasSeededInitial, noteId, open]);

  useEffect(() => {
    if (!open) return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        event.stopPropagation();
        onClose();
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [onClose, open]);

  const handleSelectSnapshot = useCallback(
    (snapshotId: string) => {
      setSelectedId(snapshotId);
      setConfirmRestore(false);
      if (hasSeededInitial && initialSelectedSnapshot?.snapshotId === snapshotId) {
        setSelectedDetail(initialSelectedSnapshot);
        return;
      }
      void loadDetail(snapshotId);
    },
    [hasSeededInitial, initialSelectedSnapshot, loadDetail],
  );

  const handleCopySnapshot = useCallback(async () => {
    if (!selectedDetail) return;
    try {
      await copyTextToClipboard(selectedDetail.content);
      setCopiedContent(true);
      showToast(t("snapshots.copiedContent", { defaultValue: "已复制快照正文" }), "info");
      window.setTimeout(() => setCopiedContent(false), 1600);
    } catch (err) {
      showToast(getErrorMessage(err, t), "error");
    }
  }, [selectedDetail, t]);

  const handleConfirmRestore = useCallback(async () => {
    if (!selectedId || restoring) return;
    setRestoring(true);
    setErrorMsg(null);
    try {
      if (onBeforeRestore) {
        await onBeforeRestore();
      }
      const restored = await restoreNoteSnapshot(noteId, selectedId);
      onRestored(restored);
      setConfirmRestore(false);
      showToast(t("snapshots.restoredToast", { defaultValue: "已回滚到所选历史快照" }), "info");
      await reloadList(null);
    } catch (err) {
      const msg = getErrorMessage(err, t);
      setErrorMsg(
        t("snapshots.restoreFailed", {
          error: msg,
          defaultValue: "回滚快照失败：{{error}}",
        }),
      );
      showToast(msg, "error");
    } finally {
      setRestoring(false);
    }
  }, [noteId, onBeforeRestore, onRestored, reloadList, restoring, selectedId, t]);

  const tabOptions = useMemo<Array<{ value: HistoryTabMode; label: string }>>(
    () => [
      { value: "diff", label: t("snapshots.tabDiff", { defaultValue: "对比当前" }) },
      { value: "preview", label: t("snapshots.tabPreview", { defaultValue: "快照全文" }) },
    ],
    [t],
  );

  const normalizedSnapshotText = useMemo(
    () =>
      selectedDetail
        ? normalizeSnapshotContentForDisplay(selectedDetail.content, selectedDetail.kind)
        : "",
    [selectedDetail],
  );

  const normalizedCurrentText = useMemo(
    () => normalizeSnapshotContentForDisplay(currentContent, currentKind),
    [currentContent, currentKind],
  );

  const diffResult = useMemo(
    () =>
      selectedDetail
        ? diffLines(normalizedSnapshotText, normalizedCurrentText)
        : { lines: [], addedCount: 0, removedCount: 0, identical: true },
    [normalizedCurrentText, normalizedSnapshotText, selectedDetail],
  );

  const metaChanges = useMemo(
    () =>
      selectedDetail
        ? computeSnapshotMetaChanges(
            {
              title: selectedDetail.title,
              category: selectedDetail.category,
              tags: selectedDetail.tags,
            },
            {
              title: noteTitle,
              category: currentCategory,
              tags: currentTags,
            },
          )
        : null,
    [currentCategory, currentTags, noteTitle, selectedDetail],
  );

  if (!open) return null;

  return (
    <div
      className="fixed inset-0 z-[9990] flex justify-end bg-black/25 backdrop-blur-[2px]"
      onMouseDown={(event) => {
        if (event.target === event.currentTarget) onClose();
      }}
      data-testid="note-history-drawer"
    >
      <aside className="w-[min(700px,94vw)] h-full bg-cloud/96 border-l border-paper-deep/45 shadow-2xl flex flex-col">
        {/* 顶栏 */}
        <div className="h-12 px-4 border-b border-paper-deep/30 flex items-center justify-between gap-2 shrink-0">
          <div className="min-w-0">
            <div className="flex items-center gap-2">
              <h2 className="text-[13.5px] font-display font-medium text-ink">
                {t("snapshots.title", { defaultValue: "历史快照" })}
              </h2>
              <span className="text-[10.5px] font-mono text-ink-ghost tabular-nums">
                {t("snapshots.count", {
                  count: snapshots.length,
                  defaultValue: "共 {{count}} 份快照",
                })}
              </span>
            </div>
            <p className="text-[10px] text-ink-ghost truncate">
              {noteTitle || t("common.untitledNote", { defaultValue: "无标题笔记" })} ·{" "}
              {t("snapshots.subtitle", { defaultValue: "本地防误改安全网 · 仅本机留存" })}
            </p>
          </div>
          <div className="flex items-center gap-1.5 shrink-0">
            <button
              type="button"
              disabled={loadingList || restoring}
              onClick={() => void reloadList(selectedId)}
              className="h-7 px-2.5 rounded-lg border border-paper-deep/45 text-[11px] text-ink-soft hover:text-bamboo hover:border-bamboo/45 cursor-pointer disabled:opacity-50"
            >
              {t("snapshots.refresh", { defaultValue: "刷新" })}
            </button>
            <button
              type="button"
              onClick={onClose}
              className="w-7 h-7 flex items-center justify-center rounded-lg text-ink-ghost hover:text-ink-soft hover:bg-paper-warm cursor-pointer"
              aria-label={t("common.back", { defaultValue: "返回" })}
            >
              <svg
                width="12"
                height="12"
                viewBox="0 0 12 12"
                fill="none"
                stroke="currentColor"
                strokeWidth="1.5"
                strokeLinecap="round"
              >
                <path d="M2 2l8 8M10 2l-8 8" />
              </svg>
            </button>
          </div>
        </div>

        {/* 主体双栏 */}
        <div className="flex-1 min-h-0 flex flex-col sm:flex-row">
          {/* 左侧快照列表 */}
          <div className="w-full sm:w-[236px] shrink-0 border-b sm:border-b-0 sm:border-r border-paper-deep/25 max-h-[38vh] sm:max-h-none overflow-y-auto p-2.5 space-y-1.5 bg-paper/45">
            {loadingList ? (
              <p className="text-[11px] text-ink-ghost px-2 py-4 text-center">
                {t("snapshots.loading", { defaultValue: "正在加载历史快照…" })}
              </p>
            ) : snapshots.length === 0 ? (
              <div className="px-2.5 py-6 text-center space-y-1.5">
                <p className="text-[12px] font-medium text-ink-soft">
                  {t("snapshots.emptyTitle", { defaultValue: "暂无历史快照" })}
                </p>
                <p className="text-[10.5px] leading-relaxed text-ink-ghost">
                  {t("snapshots.emptyHint", {
                    defaultValue:
                      "当通过 MCP 修改笔记或执行版本回滚前，系统会自动在此留存改前快照。",
                  })}
                </p>
              </div>
            ) : (
              snapshots.map((item) => {
                const isSelected = item.snapshotId === selectedId;
                const sourceMeta = snapshotSourceLabelKey(item.source);
                return (
                  <button
                    key={item.snapshotId}
                    type="button"
                    onClick={() => handleSelectSnapshot(item.snapshotId)}
                    className={`w-full text-left rounded-xl px-2.5 py-2 border transition-all cursor-pointer space-y-1 ${
                      isSelected
                        ? "border-bamboo bg-bamboo-mist/70 shadow-xs"
                        : "border-paper-deep/35 bg-cloud/75 hover:border-bamboo/35"
                    }`}
                  >
                    <div className="flex items-center justify-between gap-1.5">
                      <span
                        className={`inline-flex items-center leading-none px-1.5 py-[3px] rounded text-[9.5px] font-medium shrink-0 ${
                          item.source === "pre_restore"
                            ? "bg-amber-500/15 text-amber-700 dark:text-amber-300"
                            : "bg-bamboo-mist text-bamboo"
                        }`}
                      >
                        {t(sourceMeta.key, { defaultValue: sourceMeta.defaultValue })}
                      </span>
                      <span className="text-[9.5px] font-mono text-ink-ghost tabular-nums shrink-0">
                        {formatByteSize(item.byteSize)}
                      </span>
                    </div>
                    <p className="text-[11px] font-medium text-ink truncate">
                      {item.title || t("common.untitledNote", { defaultValue: "无标题笔记" })}
                    </p>
                    <div className="flex items-center justify-between gap-1 text-[9.5px] text-ink-ghost">
                      <span className="truncate">{item.actor}</span>
                      <span className="font-mono tabular-nums shrink-0">
                        {formatSnapshotTime(item.createdAtMs)}
                      </span>
                    </div>
                  </button>
                );
              })
            )}
          </div>

          {/* 右侧对比与预览 */}
          <div className="flex-1 min-w-0 min-h-0 flex flex-col">
            {errorMsg && (
              <div className="mx-3.5 mt-3 rounded-lg border border-red-500/35 bg-red-500/10 px-2.5 py-1.5 text-[11px] text-red-500">
                {errorMsg}
              </div>
            )}

            {loadingDetail ? (
              <div className="flex-1 flex items-center justify-center text-[11.5px] text-ink-ghost">
                {t("snapshots.loadingDetail", { defaultValue: "正在读取快照内容…" })}
              </div>
            ) : !selectedDetail ? (
              <div className="flex-1 flex items-center justify-center px-6 text-center text-[11.5px] text-ink-ghost">
                {snapshots.length === 0
                  ? t("snapshots.emptyTitle", { defaultValue: "暂无历史快照" })
                  : t("snapshots.loadingDetail", { defaultValue: "正在读取快照内容…" })}
              </div>
            ) : (
              <>
                <div className="px-4 py-2.5 border-b border-paper-deep/25 flex flex-wrap items-center justify-between gap-2 shrink-0">
                  <div className="min-w-0 space-y-0.5">
                    <div className="text-[12px] font-medium text-ink truncate">
                      {selectedDetail.title ||
                        t("common.untitledNote", { defaultValue: "无标题笔记" })}
                    </div>
                    <div className="flex flex-wrap items-center gap-2 text-[10px] text-ink-ghost">
                      <span>
                        {t("snapshots.actorLabel", {
                          actor: selectedDetail.actor,
                          defaultValue: "来源：{{actor}}",
                        })}
                      </span>
                      <span>·</span>
                      <span className="font-mono tabular-nums">
                        {formatSnapshotTime(selectedDetail.createdAtMs)}
                      </span>
                    </div>
                  </div>
                  <div className="flex items-center gap-2 shrink-0">
                    <button
                      type="button"
                      onClick={() => void handleCopySnapshot()}
                      className="h-7 px-2.5 rounded-lg border border-paper-deep/45 text-[10.5px] text-ink-soft hover:text-bamboo hover:border-bamboo/45 cursor-pointer"
                    >
                      {copiedContent
                        ? t("about.communityCopied", { defaultValue: "已复制 ✓" })
                        : t("snapshots.copyContent", { defaultValue: "复制快照正文" })}
                    </button>
                    <div className="w-[152px]">
                      <SlidingButtonGroup
                        options={tabOptions}
                        value={tab}
                        onChange={setTab}
                        buttonClassName="py-1 text-[10.5px]"
                      />
                    </div>
                  </div>
                </div>

                {/* 元信息变化提示 */}
                {metaChanges &&
                  (metaChanges.titleChanged ||
                    metaChanges.categoryChanged ||
                    metaChanges.tagsChanged) && (
                    <div className="px-4 py-2 border-b border-paper-deep/20 bg-paper-warm/40 space-y-0.5 text-[10.5px] text-ink-soft shrink-0">
                      {metaChanges.titleChanged && (
                        <p className="truncate">
                          {t("snapshots.metaChangedTitle", {
                            snapshot:
                              selectedDetail.title ||
                              t("common.untitledNote", { defaultValue: "无标题笔记" }),
                            current:
                              noteTitle || t("common.untitledNote", { defaultValue: "无标题笔记" }),
                            defaultValue: `标题变更：${selectedDetail.title} → ${noteTitle}`,
                          })}
                        </p>
                      )}
                      {metaChanges.categoryChanged && (
                        <p className="truncate">
                          {t("snapshots.metaChangedCategory", {
                            snapshot:
                              selectedDetail.category ||
                              t("snapshots.uncategorized", { defaultValue: "未分类" }),
                            current:
                              currentCategory ||
                              t("snapshots.uncategorized", { defaultValue: "未分类" }),
                            defaultValue: `分类变更：${selectedDetail.category} → ${currentCategory}`,
                          })}
                        </p>
                      )}
                      {metaChanges.tagsChanged && (
                        <p>
                          {t("snapshots.metaChangedTags", { defaultValue: "印签已变化" })}：
                          {selectedDetail.tags.map((tag) => `#${tag}`).join(" ") || "—"}
                        </p>
                      )}
                    </div>
                  )}

                {/* 对比或全文区域 */}
                <div className="flex-1 min-h-0 overflow-y-auto px-4 py-3">
                  {tab === "diff" ? (
                    <div className="space-y-2">
                      <div className="flex flex-wrap items-center justify-between gap-2 text-[10px]">
                        <span className="text-ink-ghost">
                          {t("snapshots.diffLegend", {
                            defaultValue: "红底删除为当前版有而快照无；绿底新增为快照保留的内容",
                          })}
                        </span>
                        <span className="font-mono text-ink-soft tabular-nums">
                          {diffResult.identical
                            ? t("snapshots.diffIdentical", {
                                defaultValue: "该快照正文与当前版本完全一致",
                              })
                            : t("snapshots.diffSummary", {
                                added: diffResult.addedCount,
                                removed: diffResult.removedCount,
                                defaultValue: `快照较当前：+${diffResult.addedCount} 行 / -${diffResult.removedCount} 行`,
                              })}
                        </span>
                      </div>

                      <div className="rounded-xl border border-paper-deep/35 bg-paper/65 overflow-hidden font-mono text-[11px] leading-relaxed">
                        {diffResult.lines.length === 0 ? (
                          <p className="px-3 py-4 text-center text-ink-ghost">
                            {t("snapshots.diffIdentical", {
                              defaultValue: "该快照正文与当前版本完全一致",
                            })}
                          </p>
                        ) : (
                          diffResult.lines.map((line, index) => (
                            <div
                              key={`${index}-${line.kind}`}
                              className={`flex items-start gap-2 px-2.5 py-0.5 whitespace-pre-wrap break-all ${
                                line.kind === "added"
                                  ? "bg-emerald-500/12 text-emerald-700 dark:text-emerald-300"
                                  : line.kind === "removed"
                                    ? "bg-red-500/12 text-red-600 dark:text-red-300"
                                    : "text-ink-soft"
                              }`}
                            >
                              <span className="w-3 shrink-0 select-none opacity-75">
                                {line.kind === "added" ? "+" : line.kind === "removed" ? "-" : " "}
                              </span>
                              <span className="flex-1 min-w-0">{line.text || " "}</span>
                            </div>
                          ))
                        )}
                      </div>
                    </div>
                  ) : (
                    <pre className="rounded-xl border border-paper-deep/35 bg-paper/65 p-3 text-[11.5px] font-mono leading-relaxed text-ink-soft whitespace-pre-wrap break-words select-text">
                      {normalizedSnapshotText || " "}
                    </pre>
                  )}
                </div>

                {/* 底部回滚栏 */}
                <div className="px-4 py-2.5 border-t border-paper-deep/30 bg-paper/55 flex flex-wrap items-center justify-between gap-2 shrink-0">
                  <p className="text-[10px] leading-snug text-ink-ghost flex-1 min-w-[180px]">
                    {t("snapshots.restoreHint", {
                      defaultValue: "回滚前会先自动为当前正文创建一份「回滚前备份」，可随时反悔。",
                    })}
                  </p>
                  {confirmRestore ? (
                    <div className="flex items-center gap-1.5 shrink-0">
                      <button
                        type="button"
                        disabled={restoring}
                        onClick={() => void handleConfirmRestore()}
                        className="h-8 px-3 rounded-lg bg-bamboo text-cloud text-[11px] font-medium hover:bg-bamboo-light cursor-pointer disabled:opacity-50"
                      >
                        {restoring
                          ? t("snapshots.restoring", { defaultValue: "正在回滚…" })
                          : t("snapshots.restoreConfirm", { defaultValue: "确认回滚" })}
                      </button>
                      <button
                        type="button"
                        disabled={restoring}
                        onClick={() => setConfirmRestore(false)}
                        className="h-8 px-2.5 rounded-lg border border-paper-deep/45 text-[11px] text-ink-soft hover:bg-paper-warm cursor-pointer"
                      >
                        {t("common.cancel", { defaultValue: "取消" })}
                      </button>
                    </div>
                  ) : (
                    <button
                      type="button"
                      disabled={restoring}
                      onClick={() => setConfirmRestore(true)}
                      className="h-8 px-3 rounded-lg border border-bamboo/55 text-[11px] font-medium text-bamboo hover:bg-bamboo-mist/60 cursor-pointer disabled:opacity-50 shrink-0"
                    >
                      {t("snapshots.restoreButton", { defaultValue: "回滚到此版本" })}
                    </button>
                  )}
                </div>
              </>
            )}
          </div>
        </div>
      </aside>
    </div>
  );
}
