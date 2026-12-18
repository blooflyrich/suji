//! 同步数据层（需求 2.0 三层架构的第一层）。
//!
//! 本模块只做本地计算与本地文件 IO：状态表、哈希、墓碑、三方合并、附件存储。
//! 不引入 socket / IP / 连接状态等任何网络概念，可在完全离线的环境下独立单元测试。
//! 传输层与编排层将在后续里程碑实现，且只能调用本模块暴露的接口。

pub mod attachments;
pub mod blocks;
pub mod error;
pub mod hash;
pub mod merge;
pub mod model;
pub mod sidecars;
pub mod state;
pub mod tombstone;

pub use error::DataError;
pub use hash::{attachment_hash, content_hash, sha256_hex};
pub use merge::merge_blocks;
pub use model::{
    AttachmentMeta, ConflictBlock, DocState, MergeOutcome, StateDiff, SyncState,
    ATTACHMENT_FRAME_BUDGET, SYNC_STATE_VERSION,
};
pub use sidecars::{
    OcrLineBox, OcrSidecarV1, SidecarStore, SidecarSyncMeta, MAX_SIDECAR_BYTES,
    OCR_SIDECARS_SUBDIR, OCR_SIDECAR_SCHEMA_VERSION,
};
