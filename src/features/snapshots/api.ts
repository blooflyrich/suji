import { invoke } from "@tauri-apps/api/core";
import type { Note } from "../notes/types";
import type { NoteSnapshot, NoteSnapshotMeta } from "./types";

export function listNoteSnapshots(noteId: string): Promise<NoteSnapshotMeta[]> {
  return invoke("snapshots_list", { noteId });
}

export function getNoteSnapshot(noteId: string, snapshotId: string): Promise<NoteSnapshot> {
  return invoke("snapshots_get", { noteId, snapshotId });
}

export function restoreNoteSnapshot(noteId: string, snapshotId: string): Promise<Note> {
  return invoke("snapshots_restore", { noteId, snapshotId });
}
