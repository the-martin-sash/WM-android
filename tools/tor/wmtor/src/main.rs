// wmtor — a tiny SOCKS5 front for Arti (the Rust Tor), reached only over a
// Snowflake bridge. WM runs it as one more core, like usque or psiphon: it
// prints its bootstrap progress and a "WMTOR READY" line, then serves a local
// SOCKS5 that takes the same login WM gives its other cores (WM_PROXY_AUTH).
//
// It is Tor's last-resort exit: slow, TCP and names only (no UDP), meant for
// when neither WARP nor WARP² get through. Two rendezvous ways with the broker
// are built in, matching what a phone in Russia could reach: the domain-fronted
// one over Fastly ("fronted") and the AMP-cache one over Google ("amp").

use std::env;
use std::net::SocketAddr;

use anyhow::{anyhow, Context, Result};
use std::io::Write as _;
use std::sync::Arc;
use arti_client::config::{BridgeConfigBuilder, CfgPath, TorClientConfigBuilder};
use arti_client::{TorClient, TorClientConfig};
use futures::StreamExt;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

// The STUN servers Snowflake uses to find a path to a volunteer proxy. One list
// for both rendezvous ways; it carries no spaces, so it stays a single token.
const ICE: &str = "ice=stun:stun.l.google.com:19302,stun:stun.antisip.com:3478,stun:stun.bluesip.net:3478,stun:stun.dus.net:3478,stun:stun.epygi.com:3478,stun:stun.sonetel.com:3478,stun:stun.uls.co.za:3478,stun:stun.voipgate.com:3478,stun:stun.voys.nl:3478";

// snowflake-01 and snowflake-02, the two public Snowflake bridges.
const FP1: &str = "2B280B23E1107BB62ABFC40DDCC8824814F80A72";
const FP2: &str = "8838024498816A039FCBBAB14E6F40A0843051FA";

fn bridge_lines(mode: &str) -> Result<Vec<String>> {
    // How the client reaches the Snowflake broker to get matched with a proxy.
    let rendezvous = match mode {
        // Domain fronting over Fastly, hidden behind cdn.sstatic.net.
        "fronted" => "url=https://snowflake-broker.torproject.net.global.prod.fastly.net/ front=cdn.sstatic.net",
        // AMP-cache rendezvous over Google's cdn.ampproject.org.
        "amp" => "url=https://snowflake-broker.torproject.net/ ampcache=https://cdn.ampproject.org/ front=www.google.com",
        other => return Err(anyhow!("unknown rendezvous mode {other}")),
    };
    Ok(vec![FP1, FP2]
        .into_iter()
        .map(|fp| {
            // 192.0.2.0/24 is TEST-NET-1: a placeholder address, since Snowflake
            // does not connect to the bridge directly — the proxy relays to it.
            let addr = if fp == FP1 { "192.0.2.3:80" } else { "192.0.2.4:80" };
            format!("snowflake {addr} {fp} fingerprint={fp} {rendezvous} {ICE} utls-imitate=hellorandomizedalpn")
        })
        .collect())
}

fn build(cache: &str, state: &str, pt: &str, lines: &[String]) -> Result<TorClientConfig> {
    let mut b = TorClientConfigBuilder::default();
    b.storage().cache_dir(CfgPath::new(cache.to_string()));
    b.storage().state_dir(CfgPath::new(state.to_string()));
    // Android keeps the app's files private to its own uid; the parent dirs it
    // does not own would otherwise trip Arti's permission check.
    b.storage().permissions().dangerously_trust_everyone();

    let mut taken = 0usize;
    for line in lines {
        let bridge: BridgeConfigBuilder = line.parse().with_context(|| format!("bad bridge line: {line}"))?;
        b.bridges().bridges().push(bridge);
        taken += 1;
    }
    if taken == 0 {
        return Err(anyhow!("no bridge lines"));
    }

    let mut t = arti_client::config::pt::TransportConfigBuilder::default();
    t.protocols(vec!["snowflake".parse().map_err(|e| anyhow!("protocol: {e}"))?])
        .path(CfgPath::new(pt.to_string()))
        .run_on_startup(true);
    b.bridges().transports().push(t);

    b.build().map_err(|e| anyhow!("config: {e}"))
}

#[tokio::main(flavor = "multi_thread", worker_threads = 2)]
async fn main() -> Result<()> {
    let a: Vec<String> = env::args().collect();
    if a.len() < 6 {
        return Err(anyhow!("usage: wmtor <host:port> <fronted|amp> <cache dir> <state dir> <snowflake path>"));
    }
    let bind: SocketAddr = a[1].parse().context("bind address")?;
    let mode = a[2].clone();
    let (cache, state, pt) = (a[3].clone(), a[4].clone(), a[5].clone());
    std::fs::create_dir_all(&cache).ok();
    std::fs::create_dir_all(&state).ok();

    let (user, pass) = env::var("WM_PROXY_AUTH")
        .ok()
        .and_then(|s| s.split_once(':').map(|(u, p)| (u.to_string(), p.to_string())))
        .ok_or_else(|| anyhow!("WM_PROXY_AUTH must be user:pass"))?;

    let cfg = build(&cache, &state, &pt, &bridge_lines(&mode)?)?;
    let client = TorClient::builder()
        .config(cfg)
        .create_unbootstrapped()
        .map_err(|e| anyhow!("tor client: {e}"))?;

    // Progress, so WM can show it and see the core is alive.
    {
        let c = client.clone();
        tokio::spawn(async move {
            let mut events = c.bootstrap_events();
            let mut best = 0u64;
            while let Some(status) = events.next().await {
                let pct = (status.as_frac().max(0.0) * 100.0).round() as u64;
                if pct != best {
                    best = pct;
                    println!("WMTOR PROGRESS {pct}");
                    flush();
                }
            }
        });
    }

    client.bootstrap().await.map_err(|e| anyhow!("bootstrap: {e}"))?;
    println!("WMTOR READY");
    flush();

    let listener = TcpListener::bind(bind).await.context("bind socks")?;
    loop {
        let (sock, _) = match listener.accept().await {
            Ok(s) => s,
            Err(_) => continue,
        };
        let c = client.clone();
        let (u, p) = (user.clone(), pass.clone());
        tokio::spawn(async move {
            let _ = serve(sock, c, u, p).await;
        });
    }
}

fn flush() {
    let _ = std::io::stdout().flush();
}

const VER: u8 = 0x05;

async fn serve(mut sock: TcpStream, client: Arc<TorClient<tor_rtcompat::PreferredRuntime>>, user: String, pass: String) -> Result<()> {
    sock.set_nodelay(true).ok();
    // Greeting: version, number of methods, the methods.
    let mut head = [0u8; 2];
    sock.read_exact(&mut head).await?;
    if head[0] != VER {
        return Err(anyhow!("not socks5"));
    }
    let mut methods = vec![0u8; head[1] as usize];
    sock.read_exact(&mut methods).await?;
    // Require username/password (0x02), the login WM gives every core.
    if !methods.contains(&0x02) {
        sock.write_all(&[VER, 0xFF]).await?;
        return Err(anyhow!("no user/pass method"));
    }
    sock.write_all(&[VER, 0x02]).await?;

    // Username/password auth (RFC 1929).
    let mut uhead = [0u8; 2];
    sock.read_exact(&mut uhead).await?;
    if uhead[0] != 0x01 {
        return Err(anyhow!("bad auth version"));
    }
    let mut ubuf = vec![0u8; uhead[1] as usize];
    sock.read_exact(&mut ubuf).await?;
    let mut plen = [0u8; 1];
    sock.read_exact(&mut plen).await?;
    let mut pbuf = vec![0u8; plen[0] as usize];
    sock.read_exact(&mut pbuf).await?;
    let ok = ubuf == user.as_bytes() && pbuf == pass.as_bytes();
    sock.write_all(&[0x01, if ok { 0x00 } else { 0x01 }]).await?;
    if !ok {
        return Err(anyhow!("bad login"));
    }

    // Request: version, command, reserved, address type.
    let mut req = [0u8; 4];
    sock.read_exact(&mut req).await?;
    if req[0] != VER {
        return Err(anyhow!("bad request version"));
    }
    let atyp = req[3];
    let host = match atyp {
        0x01 => {
            let mut b = [0u8; 4];
            sock.read_exact(&mut b).await?;
            std::net::Ipv4Addr::from(b).to_string()
        }
        0x04 => {
            let mut b = [0u8; 16];
            sock.read_exact(&mut b).await?;
            std::net::Ipv6Addr::from(b).to_string()
        }
        0x03 => {
            let mut l = [0u8; 1];
            sock.read_exact(&mut l).await?;
            let mut b = vec![0u8; l[0] as usize];
            sock.read_exact(&mut b).await?;
            String::from_utf8_lossy(&b).to_string()
        }
        _ => {
            reply(&mut sock, 0x08).await?;
            return Err(anyhow!("bad atyp"));
        }
    };
    let mut pb = [0u8; 2];
    sock.read_exact(&mut pb).await?;
    let port = u16::from_be_bytes(pb);

    // Only CONNECT; Tor carries no UDP.
    if req[1] != 0x01 {
        reply(&mut sock, 0x07).await?;
        return Err(anyhow!("only connect"));
    }

    // Names are resolved by the exit, never on this device.
    let mut stream = match client.connect((host.as_str(), port)).await {
        Ok(s) => s,
        Err(_) => {
            reply(&mut sock, 0x05).await?;
            return Err(anyhow!("tor could not reach {host}:{port}"));
        }
    };
    reply(&mut sock, 0x00).await?;

    tokio::io::copy_bidirectional(&mut sock, &mut stream).await.ok();
    Ok(())
}

async fn reply(sock: &mut TcpStream, code: u8) -> Result<()> {
    // Reply with a zero bound address; clients do not use it here.
    sock.write_all(&[VER, code, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await?;
    Ok(())
}
