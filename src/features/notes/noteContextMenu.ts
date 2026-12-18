import { t, type TFunction } from "i18next";
import type { NotePrivacy } from "./types";

export type NoteContextMenuAction =
  | "pin"
  | "tags"
  | "mask"
  | "vault"
  | "poster"
  | "history"
  | "export"
  | "move"
  | "delete";

export interface NoteContextMenuItem {
  action: NoteContextMenuAction;
  label: string;
  tone?: "danger";
}

export function getNoteContextMenuItems(
  translate: TFunction = t,
  isPinned = false,
  privacy: NotePrivacy = "",
): NoteContextMenuItem[] {
  const isMasked = privacy === "masked";
  const isVault = privacy === "vault";
  return [
    {
      action: "pin",
      label: isPinned
        ? translate("noteMenu.unpin", { defaultValue: "取消置顶" })
        : translate("noteMenu.pin", { defaultValue: "置顶笔记" }),
    },
    {
      action: "tags",
      label: translate("noteMenu.manageTags", { defaultValue: "管理印签（标签）…" }),
    },
    {
      action: "mask",
      label: isMasked
        ? "取消防窥遮罩"
        : isVault
          ? "改为防窥遮罩（移出暗匣）"
          : "防窥遮罩（隐藏列表摘要）",
    },
    {
      action: "vault",
      label: isVault ? "移出私密暗匣" : "移入私密暗匣",
    },
    {
      action: "poster",
      label: translate("noteMenu.poster", { defaultValue: "生成素记长图" }),
    },
    {
      action: "history",
      label: translate("noteMenu.history", { defaultValue: "历史快照…" }),
    },
    {
      action: "export",
      label: translate("noteMenu.export", { defaultValue: "导出 Markdown" }),
    },
    {
      action: "move",
      label: translate("noteMenu.moveToCategory", { defaultValue: "移动到分类…" }),
    },
    {
      action: "delete",
      label: translate("noteMenu.delete", { defaultValue: "删除笔记" }),
      tone: "danger",
    },
  ];
}
