//! 同步编排层（需求 2.0 三层架构的第三层）。
//!
//! 把数据层与传输层串成"一轮同步"的状态机：触发时机、自愈、加锁、写保护、收尾。
//! 只通过明确接口调用 data 与 transport，UI 不直接碰网络，数据层不碰 socket。

pub mod attachments;
pub mod diag;
pub mod engine;
pub mod envelope;
pub mod error;
pub mod fs_store;
pub mod guard;
pub mod model;
pub mod store;

pub use engine::{should_pull_sidecar, SyncEngine};
pub use error::SyncError;
pub use guard::{state_fingerprint, verify_write_guard, GuardVerdict, RoundBaseline};
pub use model::{SyncPhase, SyncProgress, SyncResult, SyncSettings};
pub use store::SyncDataStore;
