//! 局域网传输组合：UDP 发现 + TCP 直连 + 加密通道。
//! 这是 transport 层对编排层暴露的"可替换传输实现"。

use async_trait::async_trait;

use crate::transport::{
    channel::Channel,
    discovery::{Connector, Discovery},
    error::TransportError,
    pairing::PairingStore,
    peer::Peer,
    tcp, udp,
};

/// 局域网传输实现。同时承担发现（Discovery）与直连（Connector）职责。
pub struct LanTransport {
    discovery: udp::UdpDiscovery,
    local_device_id: String,
    pairings: Option<PairingStore>,
}

impl LanTransport {
    pub fn new(
        local_device_id: impl Into<String>,
        tcp_port: u16,
        pairings: Option<PairingStore>,
    ) -> Self {
        let id = local_device_id.into();
        Self {
            discovery: udp::UdpDiscovery::new(id.clone(), tcp_port),
            local_device_id: id,
            pairings,
        }
    }

    /// 绑定已知局域网对端 IP 缓存路径（v1.3.7 抗 VPN/广播受限单播探测）。
    pub fn with_peer_hints(mut self, path: std::path::PathBuf) -> Self {
        self.discovery = self.discovery.with_peer_hints(path);
        self
    }

    /// 启动发现循环。同步总开关关闭时不要调用。
    pub fn start(&self) -> Result<(), TransportError> {
        self.discovery.start_loops()
    }

    /// 停止发现循环（关闭总开关时调用，确保无广播/连接）。
    pub async fn stop(&self) {
        self.discovery.stop_loops().await;
    }

    /// 发现循环当前是否已成功绑定端口并运行中。
    pub fn is_running(&self) -> bool {
        self.discovery.is_running()
    }

    /// 立即发送一轮局域网广播 + 历史对端单播探测（用于前台唤醒或 WiFi 恢复后加速发现）。
    pub async fn probe_once(&self) {
        self.discovery.probe_once().await;
    }

    /// 按入站来源 IP 反查局域网发现缓存中的对端设备 ID。
    pub fn peer_id_by_ip(&self, ip: std::net::IpAddr) -> Option<String> {
        self.discovery.peer_id_by_ip(ip)
    }

    /// 用对端专属 PSK 包装原始通道为加密通道；未配对时返回原通道（明文，仅本地测试/未加密模式）。
    fn secure(&self, channel: Box<dyn Channel>, peer: &Peer) -> Box<dyn Channel> {
        if let Some(pairings) = &self.pairings {
            if peer.device_id != self.local_device_id {
                if let Some(psk) = pairings.psk_for(&self.local_device_id, &peer.device_id) {
                    return Box::new(crate::transport::pairing::SecureChannel::wrap(
                        channel,
                        psk,
                        peer.device_id.clone(),
                    ));
                }
            }
        }
        channel
    }
}

#[async_trait]
impl Discovery for LanTransport {
    async fn discover(&self) -> Result<Vec<Peer>, TransportError> {
        Discovery::discover(&self.discovery).await
    }
    async fn start(&self) -> Result<(), TransportError> {
        LanTransport::start(self)
    }
    async fn stop(&self) {
        LanTransport::stop(self).await
    }
}

#[async_trait]
impl Connector for LanTransport {
    async fn connect(&self, peer: &Peer) -> Result<Box<dyn Channel>, TransportError> {
        let connector = tcp::TcpConnector {
            local_device_id: self.local_device_id.clone(),
        };
        let raw = Connector::connect(&connector, peer).await?;
        Ok(self.secure(raw, peer))
    }

    fn listen_port(&self) -> u16 {
        // UDP 广播中声明的 TCP 端口由外部启动时传入；这里返回 0 表示由调用方管理。
        0
    }

    fn local_device_id(&self) -> &str {
        &self.local_device_id
    }
}
