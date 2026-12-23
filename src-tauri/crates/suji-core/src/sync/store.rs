//! 编排层依赖的数据源接口。
//!
//! 这是三层架构中"编排层 → 数据层"的接缝：真实实现由 NoteStore + SyncStateStore
//! 组合而成；单测注入内存 mock。编排层只认这个 trait，不认具体文件布局。

use std::collections::{BTreeMap, BTreeSet, HashSet};

use async_trait::async_trait;

use crate::data::model::{
    AttachmentMeta, CategorySyncEntry, NoteSyncMeta, PinnedTagsState, SyncState,
};
use crate::data::sidecars::SidecarSyncMeta;
use crate::sync::error::SyncError;

#[async_trait]
pub trait SyncDataStore: Send + Sync {
    /// 读取本机同步状态表。
    async fn load_state(&self) -> Result<SyncState, SyncError>;
    /// 原子写入同步状态表。
    async fn save_state(&self, state: &SyncState) -> Result<(), SyncError>;
    /// 磁盘上实际存在的笔记 doc_id 集合（供同步前自愈）。
    async fn disk_doc_ids(&self) -> Result<BTreeSet<String>, SyncError>;
    /// 读取笔记正文。
    async fn load_note(&self, doc_id: &str) -> Result<Option<String>, SyncError>;
    /// 写入笔记正文（合并结果落盘）。
    async fn save_note(&self, doc_id: &str, content: &str) -> Result<(), SyncError>;
    /// 物理删除笔记（墓碑扩散到两端后才调用）。
    async fn delete_note(&self, doc_id: &str) -> Result<(), SyncError>;
    /// 生成冲突副本（不覆盖任何一方）。
    async fn save_conflict_copy(
        &self,
        doc_id: &str,
        content: &str,
        peer_id: &str,
    ) -> Result<(), SyncError>;
    /// 读取三方合并的 base 快照。
    async fn load_base(&self, doc_id: &str) -> Result<Option<String>, SyncError>;
    /// 保存收敛后的 base 快照。
    async fn save_base(&self, doc_id: &str, content: &str) -> Result<(), SyncError>;
    /// 清理超过 max_age_days 天的冲突副本，返回被清理的文件名。
    /// 默认空实现：不持久化冲突副本的存储可忽略。
    async fn cleanup_conflict_copies(&self, _max_age_days: u64) -> Result<Vec<String>, SyncError> {
        Ok(Vec::new())
    }

    // ---- v1.2.8 媒体附件同步（图片 + 录音） -----------------------------------
    // 三个方法都给默认实现，保证内存 store（8 个 e2e）无需改动即可编译：
    // 它们会走「清单为空、无附件可传」的分支，不影响既有协议测试。

    /// 枚举本机已有媒体附件（相对路径 + SHA-256 + 字节数）。
    async fn list_attachments(&self) -> Result<Vec<AttachmentMeta>, SyncError> {
        Ok(Vec::new())
    }

    /// 读取一个媒体附件的原始字节，供对端请求时发送。
    async fn read_attachment(&self, _path: &str) -> Result<Vec<u8>, SyncError> {
        Err(SyncError::new("attachment", "该存储未实现附件读取"))
    }

    /// 校验并落盘对端发来的媒体附件，返回是否真的新增了文件（幂等）。
    async fn write_attachment(
        &self,
        _meta: &AttachmentMeta,
        _bytes: &[u8],
    ) -> Result<bool, SyncError> {
        Ok(false)
    }

    // ---- v1.2.8 笔记类型（markdown / plain） --------------------------------
    // 同步只传正文字符串，类型必须随协议一起走，否则「普通笔记」同步到
    // 另一端会被当 Markdown 打开，图片又变回一串源码。两个方法都给默认实现。

    /// 读取笔记类型，供 build_payload 随正文一起发给对端。
    async fn note_kind(&self, _doc_id: &str) -> String {
        "markdown".to_string()
    }

    /// 落盘后写入对端声明的类型；空串表示旧端，不覆盖本机。
    async fn save_note_kind(&self, _doc_id: &str, _kind: &str) -> Result<(), SyncError> {
        Ok(())
    }

    // ---- v1.2.9 元数据同步 / 确定性收敛 -----------------------------------

    /// 读取笔记元数据（标题 / 分类 / 时间 / 类型 / LWW 时钟）。
    /// 默认返回空值，内存 store 的既有协议测试无需改动。
    async fn note_meta(&self, _doc_id: &str) -> NoteSyncMeta {
        NoteSyncMeta::default()
    }

    /// 带元数据写入正文。默认退化为只写正文，保证旧实现可编译。
    async fn save_note_with_meta(
        &self,
        doc_id: &str,
        content: &str,
        _meta: &NoteSyncMeta,
    ) -> Result<(), SyncError> {
        self.save_note(doc_id, content).await
    }

    /// v4.0.1：将收敛后的置顶印签列表落盘（公开 / 暗匣独立，默认空操作兼容内存 mock）。
    async fn save_pinned_tags_sync(
        &self,
        _public_state: Option<&PinnedTagsState>,
        _vault_state: Option<&PinnedTagsState>,
    ) -> Result<bool, SyncError> {
        Ok(false)
    }

    /// v5.0.x：将收敛后的分类目录增删状态落盘（创建新分类、删除空分类目录，默认空操作兼容内存 mock）。
    async fn save_categories_sync(
        &self,
        _categories: &BTreeMap<String, CategorySyncEntry>,
    ) -> Result<bool, SyncError> {
        Ok(false)
    }

    /// 开启 `commit_merge` 批量提交窗口：合并多次 `metadata.json` 写盘与 UI 刷新通知。
    /// 默认空操作，兼容内存 mock。
    async fn begin_commit_batch(&self) {}

    /// 结束并刷盘 `commit_merge` 批量提交窗口（单次落盘 + 单次 UI 刷新）。
    async fn finish_commit_batch(&self) -> Result<(), SyncError> {
        Ok(())
    }

    /// 枚举当前所有现存笔记与附加正文中实际引用的媒体相对路径，用于过滤未引用废图。
    /// 返回 `None` 表示当前存储不启用引用过滤（兼容内存 mock 测试）。
    async fn referenced_attachment_paths(
        &self,
        _extra_contents: &[String],
    ) -> Result<Option<BTreeSet<String>>, SyncError> {
        Ok(None)
    }

    // ---- v5.0 OCR Sidecar LWW 同步 ---------------------------------------
    // 全部提供默认空实现，保证内存 mock 测试零改动即可编译。

    /// 枚举本机已有 OCR Sidecar 的同步元数据（按 `rel_path` 排序）。
    async fn list_sidecars(&self) -> Result<Vec<SidecarSyncMeta>, SyncError> {
        Ok(Vec::new())
    }

    /// 枚举活跃/回收站/待合并正文所引用图片的 SHA-256 集合，用于防回流过滤。
    /// 返回 `None` 表示当前存储不启用引用过滤（兼容内存 mock 测试）。
    async fn referenced_sidecar_image_hashes(
        &self,
        _extra_contents: &[String],
    ) -> Result<Option<HashSet<String>>, SyncError> {
        Ok(None)
    }

    /// 读取指定 Sidecar 相对路径的原始 JSON 字节。
    async fn read_sidecar(&self, _rel_path: &str) -> Result<Vec<u8>, SyncError> {
        Err(SyncError::new("sidecar", "该存储未实现 Sidecar 读取"))
    }

    /// 校验并落盘对端发来的 Sidecar；若本机已有同内容或更优版本则返回 `Ok(false)`。
    async fn write_sidecar(
        &self,
        _meta: &SidecarSyncMeta,
        _bytes: &[u8],
    ) -> Result<bool, SyncError> {
        Ok(false)
    }

    /// 一批 Sidecar 同步落盘完成后按需聚合标记搜索索引脏标并通知 UI 刷新。
    async fn notify_sidecars_updated(&self) {}

    /// 当前时间（Unix 毫秒）。可注入以便单测确定性。
    fn now_ms(&self) -> i64;
}
