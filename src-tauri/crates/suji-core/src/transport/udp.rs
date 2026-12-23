//! 局域网设备发现（需求 2.1）：UDP 广播回退方案。
//!
//! mDNS 不可用时回退到固定端口广播 设备ID + TCP端口。
//! 发现层只做"找到对方"，不做认证；认证由 pairing 模块负责。
//!
//! 报文为单行文本（便于抓包排错）：`FLORAL-DISC|设备ID|TCP端口|时间戳`。
//!
//! v1.3.7 抗 VPN/TUN 改造：
//! Windows（Mihomo/Clash TUN）与 Android（VPN `tun0`）开启后，系统默认路由会指向
//! TUN 虚拟网卡，导致只向 `255.255.255.255` 发广播的包被吞进隧道、根本发不到
//! WiFi 局域网（如 `192.168.110.0/24`）。因此这里同时采取三层保障：
//! 1. 枚举本机所有活跃的局域网 IPv4 接口，向各网段定向广播地址（如 `192.168.110.255`）
//!    发包（Windows 上还显式绑定到局域网本机 IP 发送，彻底绕开 TUN 默认路由）；
//! 2. 持久化最近发现的对端 IP（`peer_hints.json`），定时发送单播探测，穿透
//!    禁止广播的路由器或 Android 省电策略；
//! 3. 收到对端广播时立即单播回包（按设备限频防风暴），只要任一方向可达即双端互通。

use std::{
    collections::{BTreeMap, BTreeSet},
    net::{IpAddr, Ipv4Addr, SocketAddr, UdpSocket},
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

use async_trait::async_trait;
use tokio::task::JoinHandle;

use crate::transport::{discovery::Discovery, error::TransportError, peer::Peer};

/// 固定发现端口（需求：UDP 广播用固定端口）。
pub const DISCOVERY_PORT: u16 = 17320;
const BROADCAST_INTERVAL: Duration = Duration::from_secs(2);
/// 对端记录超过此时长未再广播则视为离线。
const PEER_TTL_MS: u128 = 8000;
/// 收到对端发现报文后，单播回包的最小间隔，避免双端互相回包形成风暴。
const UNICAST_REPLY_MIN_INTERVAL_MS: u128 = 1500;
/// 最多持久化保存的已知局域网对端 IP 数。
const MAX_PEER_HINTS: usize = 8;
/// 局域网广播接口列表缓存 TTL（避免每 2s 轮询 `GetIpAddrTable`/`getifaddrs`；`probe_once` 会强制刷新）。
const IFACE_CACHE_TTL: Duration = Duration::from_secs(20);

type CachedInterfaces = Arc<Mutex<Option<(Instant, Vec<(Ipv4Addr, Ipv4Addr)>)>>>;

fn now_ms() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0)
}

fn encode_discovery(device_id: &str, tcp_port: u16) -> String {
    format!("FLORAL-DISC|{device_id}|{tcp_port}|{}", now_ms())
}

fn decode_discovery(text: &str) -> Option<(String, u16, u128)> {
    let parts: Vec<&str> = text.trim().split('|').collect();
    if parts.len() != 4 || parts[0] != "FLORAL-DISC" {
        return None;
    }
    let port = parts[2].parse::<u16>().ok()?;
    let ts = parts[3].parse::<u128>().ok()?;
    Some((parts[1].to_string(), port, ts))
}

/// 根据本机 IPv4 与子网掩码计算定向子网广播地址；过滤回环、链路本地、
/// 代理/基准测试 TUN（如 Mihomo `198.18.0.0/15`）及 `/30`–`/32` 点对点隧道接口。
fn subnet_broadcast(ip: Ipv4Addr, mask: Ipv4Addr) -> Option<Ipv4Addr> {
    if !is_lan_ipv4(ip) {
        return None;
    }
    let ip_u32 = u32::from(ip);
    let mask_u32 = u32::from(mask);
    // 掩码为空或 >= /30（如 VPN TUN 常用的 /30、/32）不是普通局域网广播网段。
    if mask_u32 == 0 || mask_u32 >= 0xFFFF_FFFC {
        return None;
    }
    let bcast = Ipv4Addr::from(ip_u32 | !mask_u32);
    if bcast == Ipv4Addr::BROADCAST || bcast == ip {
        return None;
    }
    Some(bcast)
}

/// 判断是否为可能承载局域网直连的 IPv4 地址（排除回环、APIPA、基准测试/Mihomo TUN 网段）。
fn is_lan_ipv4(ip: Ipv4Addr) -> bool {
    if ip.is_unspecified() || ip.is_loopback() || ip.is_link_local() || ip.is_multicast() {
        return false;
    }
    let octets = ip.octets();
    // 198.18.0.0/15：RFC 2544 基准测试地址，Clash / Mihomo fake-ip TUN 默认占用该段。
    if octets[0] == 198 && (octets[1] == 18 || octets[1] == 19) {
        return false;
    }
    true
}

/// 枚举本机所有活跃局域网 IPv4 接口的 `(本机 IP, 定向子网广播地址)`。
fn local_lan_broadcast_interfaces() -> Vec<(Ipv4Addr, Ipv4Addr)> {
    #[cfg(target_os = "windows")]
    {
        windows_lan_broadcast_interfaces()
    }
    #[cfg(unix)]
    {
        unix_lan_broadcast_interfaces()
    }
    #[cfg(not(any(target_os = "windows", unix)))]
    {
        Vec::new()
    }
}

#[cfg(target_os = "windows")]
fn windows_lan_broadcast_interfaces() -> Vec<(Ipv4Addr, Ipv4Addr)> {
    use windows_sys::Win32::Foundation::ERROR_INSUFFICIENT_BUFFER;
    use windows_sys::Win32::NetworkManagement::IpHelper::{GetIpAddrTable, MIB_IPADDRTABLE};

    let mut size: u32 = 0;
    let first = unsafe { GetIpAddrTable(std::ptr::null_mut(), &mut size, 0) };
    if first != ERROR_INSUFFICIENT_BUFFER || size == 0 {
        return Vec::new();
    }
    let mut buf = vec![0u8; size as usize];
    let ret = unsafe { GetIpAddrTable(buf.as_mut_ptr() as *mut MIB_IPADDRTABLE, &mut size, 0) };
    if ret != 0 {
        return Vec::new();
    }
    let table = unsafe { &*(buf.as_ptr() as *const MIB_IPADDRTABLE) };
    let count = table.dwNumEntries as usize;
    let rows = unsafe { std::slice::from_raw_parts(table.table.as_ptr(), count) };

    let mut out = Vec::new();
    let mut seen = BTreeSet::new();
    for row in rows {
        // Windows MIB_IPADDRROW 的 dwAddr/dwMask 为网络字节序（u32::to_ne_bytes 即 IPv4 四字节）。
        let ip = Ipv4Addr::from(row.dwAddr.to_ne_bytes());
        let mask = Ipv4Addr::from(row.dwMask.to_ne_bytes());
        if let Some(bcast) = subnet_broadcast(ip, mask) {
            if seen.insert((ip, bcast)) {
                out.push((ip, bcast));
            }
        }
    }
    out
}

#[cfg(unix)]
fn unix_lan_broadcast_interfaces() -> Vec<(Ipv4Addr, Ipv4Addr)> {
    let mut ifap: *mut libc::ifaddrs = std::ptr::null_mut();
    if unsafe { libc::getifaddrs(&mut ifap) } != 0 || ifap.is_null() {
        return Vec::new();
    }
    let mut out = Vec::new();
    let mut seen = BTreeSet::new();
    let mut cur = ifap;
    while !cur.is_null() {
        let ifa = unsafe { &*cur };
        let flags = ifa.ifa_flags as i32;
        let up = (flags & libc::IFF_UP) != 0;
        let broadcast_cap = (flags & libc::IFF_BROADCAST) != 0;
        let loopback = (flags & libc::IFF_LOOPBACK) != 0;
        let p2p = (flags & libc::IFF_POINTOPOINT) != 0;

        if up && broadcast_cap && !loopback && !p2p && !ifa.ifa_addr.is_null() {
            let sa = unsafe { &*ifa.ifa_addr };
            if sa.sa_family as i32 == libc::AF_INET {
                let sin = unsafe { &*(ifa.ifa_addr as *const libc::sockaddr_in) };
                let ip = Ipv4Addr::from(u32::from_be(sin.sin_addr.s_addr));
                let mask = if !ifa.ifa_netmask.is_null() {
                    let m_sa = unsafe { &*ifa.ifa_netmask };
                    if m_sa.sa_family as i32 == libc::AF_INET {
                        let m_sin = unsafe { &*(ifa.ifa_netmask as *const libc::sockaddr_in) };
                        Some(Ipv4Addr::from(u32::from_be(m_sin.sin_addr.s_addr)))
                    } else {
                        None
                    }
                } else {
                    None
                };
                if let Some(mask) = mask {
                    if let Some(bcast) = subnet_broadcast(ip, mask) {
                        if seen.insert((ip, bcast)) {
                            out.push((ip, bcast));
                        }
                    }
                }
            }
        }
        cur = ifa.ifa_next;
    }
    unsafe { libc::freeifaddrs(ifap) };
    out
}

fn load_peer_hints(path: &Path) -> Vec<Ipv4Addr> {
    let Ok(text) = std::fs::read_to_string(path) else {
        return Vec::new();
    };
    let Ok(ips) = serde_json::from_str::<Vec<String>>(&text) else {
        return Vec::new();
    };
    ips.into_iter()
        .filter_map(|s| s.parse::<Ipv4Addr>().ok())
        .filter(|ip| is_lan_ipv4(*ip))
        .take(MAX_PEER_HINTS)
        .collect()
}

fn save_peer_hints(path: &Path, ips: &[Ipv4Addr]) {
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let list: Vec<String> = ips
        .iter()
        .take(MAX_PEER_HINTS)
        .map(|ip| ip.to_string())
        .collect();
    if let Ok(json) = serde_json::to_string_pretty(&list) {
        let tmp = path.with_extension("json.tmp");
        if std::fs::write(&tmp, &json).is_ok() {
            let _ = std::fs::rename(&tmp, path);
        }
    }
}

/// 在 Windows 多网卡 / TUN 环境下，绑定具体局域网 IP 后再发广播可强制数据包从该物理网卡发出，
/// 不会被默认路由（Mihomo / Clash TUN）吞掉。
#[cfg(target_os = "windows")]
fn send_via_interface(local_ip: Ipv4Addr, bcast_ip: Ipv4Addr, discovery_port: u16, payload: &[u8]) {
    if let Ok(sock) = UdpSocket::bind((local_ip, 0)) {
        let _ = sock.set_broadcast(true);
        let _ = sock.send_to(
            payload,
            SocketAddr::new(IpAddr::V4(bcast_ip), discovery_port),
        );
        let _ = sock.send_to(
            payload,
            SocketAddr::new(IpAddr::V4(Ipv4Addr::BROADCAST), discovery_port),
        );
    }
}

/// UDP 广播发现器。内部维护 peer 表（带 TTL），并周期性广播自身。
pub struct UdpDiscovery {
    device_id: String,
    tcp_port: u16,
    discovery_port: u16,
    peers: Arc<Mutex<BTreeMap<String, (Peer, u128)>>>,
    /// 最近发现过的对端 IP（用于单播探测穿透广播受限网络或 VPN）。
    peer_hints: Arc<Mutex<Vec<Ipv4Addr>>>,
    peer_hints_path: Option<PathBuf>,
    cached_ifaces: CachedInterfaces,
    tx_sock: Arc<Mutex<Option<Arc<tokio::net::UdpSocket>>>>,
    tasks: Mutex<Vec<JoinHandle<()>>>,
    running: Arc<std::sync::atomic::AtomicBool>,
}

async fn cached_lan_interfaces(
    cache: &CachedInterfaces,
    force_refresh: bool,
) -> Vec<(Ipv4Addr, Ipv4Addr)> {
    if !force_refresh {
        if let Ok(guard) = cache.lock() {
            if let Some((at, list)) = guard.as_ref() {
                if at.elapsed() < IFACE_CACHE_TTL {
                    return list.clone();
                }
            }
        }
    }
    let fresh = tokio::task::spawn_blocking(local_lan_broadcast_interfaces)
        .await
        .unwrap_or_default();
    if let Ok(mut guard) = cache.lock() {
        *guard = Some((Instant::now(), fresh.clone()));
    }
    fresh
}

async fn send_discovery_probe(
    tx_sock: &tokio::net::UdpSocket,
    device_id: &str,
    tcp_port: u16,
    discovery_port: u16,
    peer_hints: &Arc<Mutex<Vec<Ipv4Addr>>>,
    iface_cache: &CachedInterfaces,
    force_refresh_ifaces: bool,
) {
    let limited_target = SocketAddr::new(IpAddr::V4(Ipv4Addr::BROADCAST), discovery_port);
    let msg = encode_discovery(device_id, tcp_port);
    let payload = msg.as_bytes();

    // 1. 通用受限广播兜底（无 TUN 时即可命中）
    let _ = tx_sock.send_to(payload, limited_target).await;

    // 2. 向本机所有局域网 IPv4 接口的定向子网广播地址发包，绕开 VPN/TUN 默认路由
    let interfaces = cached_lan_interfaces(iface_cache, force_refresh_ifaces).await;
    let mut sent_bcasts = BTreeSet::new();
    for (_local_ip, bcast_ip) in &interfaces {
        if sent_bcasts.insert(*bcast_ip) {
            let subnet_target = SocketAddr::new(IpAddr::V4(*bcast_ip), discovery_port);
            let _ = tx_sock.send_to(payload, subnet_target).await;
        }
    }
    // Windows 下在 Mihomo/Clash TUN 存在时，按接口绑定源 IP 发送广播更可靠；
    // 放入 spawn_blocking 避免阻塞 Tokio worker。
    #[cfg(target_os = "windows")]
    if !interfaces.is_empty() {
        let payload_owned = payload.to_vec();
        let ifaces_owned = interfaces;
        let _ = tokio::task::spawn_blocking(move || {
            for (local_ip, bcast_ip) in ifaces_owned {
                send_via_interface(local_ip, bcast_ip, discovery_port, &payload_owned);
            }
        })
        .await;
    }

    // 3. 向历史已发现的对端 IP 发单播探测，穿透广播过滤或省电休眠
    let hints: Vec<Ipv4Addr> = peer_hints.lock().map(|g| g.clone()).unwrap_or_default();
    for hint_ip in hints {
        let target = SocketAddr::new(IpAddr::V4(hint_ip), discovery_port);
        let _ = tx_sock.send_to(payload, target).await;
    }
}

impl UdpDiscovery {
    pub fn new(device_id: impl Into<String>, tcp_port: u16) -> Self {
        Self {
            device_id: device_id.into(),
            tcp_port,
            discovery_port: DISCOVERY_PORT,
            peers: Arc::new(Mutex::new(BTreeMap::new())),
            peer_hints: Arc::new(Mutex::new(Vec::new())),
            peer_hints_path: None,
            cached_ifaces: Arc::new(Mutex::new(None)),
            tx_sock: Arc::new(Mutex::new(None)),
            tasks: Mutex::new(Vec::new()),
            running: Arc::new(std::sync::atomic::AtomicBool::new(false)),
        }
    }

    /// 覆盖监听与广播的目标 UDP 端口（供单元测试绑定临时端口，避免与 17320 冲突）。
    pub fn with_discovery_port(mut self, port: u16) -> Self {
        self.discovery_port = port;
        self
    }

    /// 当前 UDP 发现循环是否已成功绑定端口并处于运行状态。
    pub fn is_running(&self) -> bool {
        self.running.load(std::sync::atomic::Ordering::SeqCst)
    }

    /// 绑定已知对端 IP 缓存文件，重启后即使广播受阻也能单播探测快速发现对端。
    pub fn with_peer_hints(mut self, path: PathBuf) -> Self {
        let loaded = load_peer_hints(&path);
        if let Ok(mut hints) = self.peer_hints.lock() {
            *hints = loaded;
        }
        self.peer_hints_path = Some(path);
        self
    }

    /// 启动后台广播与接收循环。同步总开关关闭时不要调用本方法。
    pub fn start_loops(&self) -> Result<(), TransportError> {
        let running = self.running.clone();
        if running.swap(true, std::sync::atomic::Ordering::SeqCst) {
            return Ok(()); // 已启动
        }

        let discovery_port = self.discovery_port;
        // 绑定 0.0.0.0:discovery_port，开启广播并设为非阻塞；任一步失败必须回滚 `running` 状态，
        // 否则端口暂时占用后会导致后续重试直接空返回、发现永久失效。
        let bind_res: Result<Arc<tokio::net::UdpSocket>, TransportError> = (|| {
            let std_sock = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, discovery_port))
                .map_err(|e| TransportError::new("bind", format!("UDP 绑定失败: {e}")))?;
            std_sock.set_broadcast(true).ok();
            std_sock
                .set_nonblocking(true)
                .map_err(|e| TransportError::new("bind", format!("设置 UDP 非阻塞失败: {e}")))?;
            let tokio_sock = tokio::net::UdpSocket::from_std(std_sock)
                .map_err(|e| TransportError::new("bind", e.to_string()))?;
            Ok(Arc::new(tokio_sock))
        })();
        let sock = match bind_res {
            Ok(s) => s,
            Err(e) => {
                running.store(false, std::sync::atomic::Ordering::SeqCst);
                return Err(e);
            }
        };
        if let Ok(mut slot) = self.tx_sock.lock() {
            *slot = Some(sock.clone());
        }

        let device_id = self.device_id.clone();
        let tcp_port = self.tcp_port;
        let peers = self.peers.clone();
        let running_rx = running.clone();
        let rx_sock = sock.clone();
        let rx_hints = self.peer_hints.clone();
        let rx_hints_path = self.peer_hints_path.clone();

        let recv_task = tokio::spawn(async move {
            let mut buf = [0u8; 512];
            let mut last_reply_ms: BTreeMap<String, u128> = BTreeMap::new();
            while running_rx.load(std::sync::atomic::Ordering::SeqCst) {
                let (len, src) = match rx_sock.recv_from(&mut buf).await {
                    Ok(v) => v,
                    Err(_) => {
                        tokio::time::sleep(Duration::from_millis(100)).await;
                        continue;
                    }
                };
                let text = String::from_utf8_lossy(&buf[..len]);
                let Some((peer_id, peer_tcp_port, ts)) = decode_discovery(&text) else {
                    continue;
                };
                if peer_id == device_id {
                    continue; // 忽略自己的广播（多网卡可能收到）
                }
                let now = now_ms();
                if now.saturating_sub(ts) > PEER_TTL_MS {
                    continue; // 过期报文
                }
                if let IpAddr::V4(ipv4) = src.ip() {
                    let peer = Peer::new(peer_id.clone(), ipv4.to_string(), peer_tcp_port);
                    {
                        let mut map = peers.lock().unwrap();
                        map.insert(peer_id.clone(), (peer, now));
                    }
                    // 记住对端局域网 IP，后续重启可直接单播探测；仅在新增未知 IP 时落盘，
                    // 避免 2+ 对端同时在线时因 index 0 交替互换而每 2 秒反复覆写 `peer_hints.json`。
                    if is_lan_ipv4(ipv4) {
                        let newly_added = {
                            let mut hints = rx_hints.lock().unwrap();
                            let existed = hints.contains(&ipv4);
                            if hints.first().copied() != Some(ipv4) {
                                hints.retain(|x| *x != ipv4);
                                hints.insert(0, ipv4);
                                hints.truncate(MAX_PEER_HINTS);
                            }
                            if !existed {
                                Some(hints.clone())
                            } else {
                                None
                            }
                        };
                        if let (Some(list), Some(path)) = (newly_added, rx_hints_path.clone()) {
                            tokio::task::spawn_blocking(move || {
                                save_peer_hints(&path, &list);
                            });
                        }
                    }
                    // 立即单播回复自身信息（限频防风暴）：只要一端广播可达，双端即可互通。
                    let should_reply = last_reply_ms
                        .get(&peer_id)
                        .map(|prev| now.saturating_sub(*prev) >= UNICAST_REPLY_MIN_INTERVAL_MS)
                        .unwrap_or(true);
                    if should_reply {
                        last_reply_ms.insert(peer_id, now);
                        let reply = encode_discovery(&device_id, tcp_port);
                        let reply_addr = SocketAddr::new(IpAddr::V4(ipv4), discovery_port);
                        let _ = rx_sock.send_to(reply.as_bytes(), reply_addr).await;
                    }
                }
            }
        });

        let tx_device = self.device_id.clone();
        let running_tx = running.clone();
        let tx_hints = self.peer_hints.clone();
        let tx_ifaces = self.cached_ifaces.clone();
        let tx_sock = sock;
        let tx_task = tokio::spawn(async move {
            while running_tx.load(std::sync::atomic::Ordering::SeqCst) {
                send_discovery_probe(
                    &tx_sock,
                    &tx_device,
                    tcp_port,
                    discovery_port,
                    &tx_hints,
                    &tx_ifaces,
                    false,
                )
                .await;
                tokio::time::sleep(BROADCAST_INTERVAL).await;
            }
        });

        let mut tasks = self.tasks.lock().unwrap();
        tasks.push(recv_task);
        tasks.push(tx_task);
        Ok(())
    }

    /// 立即向局域网广播与历史对端单播一次发现探测（用于切回前台或 WiFi 重连后快速刷新在线列表）。
    pub async fn probe_once(&self) {
        if !self.running.load(std::sync::atomic::Ordering::SeqCst) {
            return;
        }
        let sock = self.tx_sock.lock().ok().and_then(|g| g.clone());
        if let Some(sock) = sock {
            send_discovery_probe(
                &sock,
                &self.device_id,
                self.tcp_port,
                self.discovery_port,
                &self.peer_hints,
                &self.cached_ifaces,
                true,
            )
            .await;
        }
    }

    /// 按来源 IP 查找最近发现的对端设备 ID（供被动入站端优先选择对应 PSK）。
    pub fn peer_id_by_ip(&self, ip: IpAddr) -> Option<String> {
        let target = ip.to_string();
        let map = self.peers.lock().ok()?;
        map.values()
            .filter(|(p, _)| p.ip == target)
            .max_by_key(|(_, seen)| *seen)
            .map(|(p, _)| p.device_id.clone())
    }

    /// 停止广播与接收循环。同步总开关关闭时调用，确保无任何局域网收发。
    pub async fn stop_loops(&self) {
        self.running
            .store(false, std::sync::atomic::Ordering::SeqCst);
        if let Ok(mut slot) = self.tx_sock.lock() {
            *slot = None;
        }
        let handles: Vec<_> = self.tasks.lock().unwrap().drain(..).collect();
        for h in handles {
            h.abort();
            let _ = h.await;
        }
    }
}

#[async_trait]
impl Discovery for UdpDiscovery {
    async fn discover(&self) -> Result<Vec<Peer>, TransportError> {
        // 先淘汰 TTL 过期记录，再返回。
        let mut map = self.peers.lock().unwrap();
        let now = now_ms();
        map.retain(|_, (_, seen)| now.saturating_sub(*seen) <= PEER_TTL_MS);
        Ok(map.values().map(|(p, _)| p.clone()).collect())
    }

    async fn start(&self) -> Result<(), TransportError> {
        self.start_loops()
    }

    async fn stop(&self) {
        self.stop_loops().await;
    }
}

impl Drop for UdpDiscovery {
    fn drop(&mut self) {
        self.running
            .store(false, std::sync::atomic::Ordering::SeqCst);
        for h in self.tasks.lock().unwrap().iter() {
            h.abort();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn discovery_message_round_trip() {
        let msg = encode_discovery("dev-a", 17321);
        let (id, port, ts) = decode_discovery(&msg).unwrap();
        assert_eq!(id, "dev-a");
        assert_eq!(port, 17321);
        assert!(ts > 0);
    }

    #[test]
    fn decode_rejects_garbage() {
        assert!(decode_discovery("garbage").is_none());
        assert!(decode_discovery("FLORAL-DISC|a|notnum|123").is_none());
        assert!(decode_discovery("WRONG|a|12|123").is_none());
    }

    #[test]
    fn subnet_broadcast_computes_lan_and_filters_tun() {
        assert_eq!(
            subnet_broadcast(
                Ipv4Addr::new(192, 168, 110, 171),
                Ipv4Addr::new(255, 255, 255, 0)
            ),
            Some(Ipv4Addr::new(192, 168, 110, 255))
        );
        // Mihomo fake-ip TUN (198.18.0.1/30) 与 Android tun0 (172.19.0.1/30) 均应被过滤
        assert_eq!(
            subnet_broadcast(
                Ipv4Addr::new(198, 18, 0, 1),
                Ipv4Addr::new(255, 255, 255, 252)
            ),
            None
        );
        assert_eq!(
            subnet_broadcast(
                Ipv4Addr::new(172, 19, 0, 1),
                Ipv4Addr::new(255, 255, 255, 252)
            ),
            None
        );
        // 回环与链路本地过滤
        assert_eq!(
            subnet_broadcast(Ipv4Addr::new(127, 0, 0, 1), Ipv4Addr::new(255, 0, 0, 0)),
            None
        );
        assert_eq!(
            subnet_broadcast(
                Ipv4Addr::new(169, 254, 38, 120),
                Ipv4Addr::new(255, 255, 0, 0)
            ),
            None
        );
    }

    #[tokio::test]
    async fn start_loops_resets_running_on_bind_conflict_and_recovers() {
        let blocker = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).unwrap();
        let port = blocker.local_addr().unwrap().port();
        let disc = UdpDiscovery::new("dev-retry", 17321).with_discovery_port(port);

        let err = disc.start_loops().unwrap_err();
        assert_eq!(err.code, "bind");
        assert!(!disc.is_running());

        drop(blocker);
        disc.start_loops().unwrap();
        assert!(disc.is_running());

        disc.stop_loops().await;
        assert!(!disc.is_running());
    }

    #[tokio::test]
    async fn stop_loops_releases_udp_port_immediately() {
        let probe = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).unwrap();
        let port = probe.local_addr().unwrap().port();
        drop(probe);

        let disc = UdpDiscovery::new("dev-stop", 17321).with_discovery_port(port);
        disc.start_loops().unwrap();
        assert!(disc.is_running());

        disc.stop_loops().await;
        assert!(!disc.is_running());

        let rebound = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, port));
        assert!(
            rebound.is_ok(),
            "stop_loops 返回后 UDP 端口应立即释放: {:?}",
            rebound.err()
        );
    }
}
