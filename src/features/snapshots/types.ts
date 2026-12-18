export interface NoteSnapshotMeta {
  snapshotId: string;
  noteId: string;
  createdAtMs: number;
  source: string;
  actor: string;
  title: string;
  category: string;
  kind: string;
  tags: string[];
  contentHash: string;
  byteSize: number;
}

export interface NoteSnapshot {
  snapshotId: string;
  noteId: string;
  createdAtMs: number;
  source: string;
  actor: string;
  title: string;
  category: string;
  kind: string;
  tags: string[];
  privacy: string;
  contentHash: string;
  content: string;
}
