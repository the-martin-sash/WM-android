// wmtor — a tiny SOCKS5 front for Arti (the Rust Tor), reached only over a
// Snowflake bridge. WM runs it as one more core, like usque or psiphon: it
// prints its bootstrap progress and a "WMTOR READY" line, then serves a local
// SOCKS5 that takes the same login WM gives its other cores (WM_PROXY_AUTH).
//
// It is Tor's last-resort exit: slow, TCP and names only (no UDP), meant for
// when neither WARP nor WARP² get through. Two rendezvous ways with the broker
// are built in, matching what a phone in Russia could reach: the domain-fronted
// one over a CDN ("fronted") and the AMP-cache one over Google ("amp").

use std::env;
use std::net::SocketAddr;

use anyhow::{anyhow, Context, Result};
use std::io::Write as _;
use std::sync::{Arc, Mutex};
use arti_client::config::{BridgeConfigBuilder, CfgPath, TorClientConfigBuilder};
use arti_client::{StreamPrefs, TorClient, TorClientConfig};
use futures::StreamExt;
use tor_error::ErrorReport as _;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tor_geoip::{CountryCode, GeoipDb};
use tor_linkspec::HasAddrs;
use tor_proto::client::stream::ClientStreamCtrl;

// The bridges as Tor Browser has them, by way of CluvexStudio/Aether (December
// 2026). The older front over Fastly is gone, and so are some STUN servers.
const ICE: &str = "ice=stun:stun.epygi.com:3478,stun:stun.uls.co.za:3478,stun:stun.voipgate.com:3478,stun:stun.mixvoip.com:3478,stun:stun.telnyx.com:3478,stun:stun.hot-chilli.net:3478,stun:stun.fitauto.ru:3478,stun:stun.m-online.net:3478";

// snowflake-01 and snowflake-02; the addresses are placeholders (TEST-NET-1),
// a volunteer's proxy passes the traffic on to the bridge.
const BRIDGES: [(&str, &str); 2] = [
    ("192.0.2.3:80", "2B280B23E1107BB62ABFC40DDCC8824814F80A72"),
    ("192.0.2.4:80", "8838024498816A039FCBBAB14E6F40A0843051FA"),
];

fn bridge_lines(mode: &str) -> Result<Vec<String>> {
    // how the broker is asked for a proxy
    let rendezvous = match mode {
        "fronted" => "url=https://1098762253.rsc.cdn77.org/ fronts=app.datapacket.com,www.datapacket.com",
        "amp" => "url=https://snowflake-broker.torproject.net/ ampcache=https://cdn.ampproject.org/ front=www.google.com",
        other => return Err(anyhow!("unknown rendezvous mode {other}")),
    };
    Ok(BRIDGES
        .iter()
        .map(|(addr, fp)| format!("snowflake {addr} {fp} fingerprint={fp} {rendezvous} {ICE} utls-imitate=hellorandomizedalpn"))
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
    // two of them are linked in, and rustls wants to be told which to take
    #[allow(deprecated)]
    rustls::crypto::ring::default_provider().install_default().ok();
    // Arti hides addresses in its log itself
    tracing_subscriber::fmt().with_max_level(tracing::Level::INFO).with_ansi(false).without_time().with_writer(std::io::stdout).init();
    let a: Vec<String> = env::args().collect();
    if a.len() < 6 {
        return Err(anyhow!("usage: wmtor <host:port> <fronted|amp> <cache dir> <state dir> <snowflake path>"));
    }
    let bind: SocketAddr = a[1].parse().context("bind address")?;
    let mode = a[2].clone();
    let (cache, state, pt) = (a[3].clone(), a[4].clone(), a[5].clone());
    std::fs::create_dir_all(&cache).ok();
    std::fs::create_dir_all(&state).ok();

    // WM_COUNTRY: two letters, the sites are to see an address from there
    let mut prefs = StreamPrefs::new();
    if let Some(cc) = env::var("WM_COUNTRY").ok().filter(|s| !s.is_empty()) {
        prefs.exit_country(cc.parse::<CountryCode>().map_err(|e| anyhow!("country: {e}"))?);
    }

    let (user, pass) = env::var("WM_PROXY_AUTH")
        .ok()
        .and_then(|s| s.split_once(':').map(|(u, p)| (u.to_string(), p.to_string())))
        .ok_or_else(|| anyhow!("WM_PROXY_AUTH must be user:pass"))?;

    let cfg = build(&cache, &state, &pt, &bridge_lines(&mode)?)?;
    let client = TorClient::builder()
        .config(cfg)
        .create_unbootstrapped()
        .map_err(|e| anyhow!("tor client: {e}"))?;

    // Progress with Arti's own words, also about what blocks it
    {
        let c = client.clone();
        tokio::spawn(async move {
            let mut events = c.bootstrap_events();
            let mut shown = String::new();
            while let Some(status) = events.next().await {
                let line = format!("WMTOR PROGRESS {:.0} {status}", status.as_frac().max(0.0) * 100.0);
                if line != shown {
                    println!("{line}");
                    flush();
                    shown = line;
                }
            }
        });
    }

    // A proxy may vanish in the middle: what has been loaded is kept, WM decides when it is enough
    while let Err(e) = client.bootstrap().await {
        println!("WMTOR bootstrap failed, again: {}", e.report());
        flush();
        tokio::time::sleep(std::time::Duration::from_secs(3)).await;
    }
    let listener = TcpListener::bind(bind).await.context("bind socks")?;
    println!("WMTOR READY");
    flush();
    let exits = Arc::new(Exits { db: GeoipDb::new_embedded(), last: Mutex::new(String::new()) });
    loop {
        let (sock, _) = match listener.accept().await {
            Ok(s) => s,
            Err(_) => continue,
        };
        let c = client.clone();
        let (u, p, f, x) = (user.clone(), pass.clone(), prefs.clone(), exits.clone());
        tokio::spawn(async move {
            let _ = serve(sock, c, u, p, f, x).await;
        });
    }
}

fn flush() {
    let _ = std::io::stdout().flush();
}

/// Tells WM the country of the relay the traffic leaves from, whenever it changes.
struct Exits {
    db: Arc<GeoipDb>,
    last: Mutex<String>,
}

impl Exits {
    fn tell(&self, stream: &arti_client::DataStream) {
        let relay = stream.client_stream_ctrl().and_then(|c| c.tunnel()).and_then(|t| t.last_hop_info().ok().flatten());
        let country = relay.and_then(|r| r.addrs().find_map(|a| self.db.lookup_country_code(a.ip()).map(|c| c.to_string())));
        if let (Some(c), Ok(mut last)) = (country, self.last.lock()) {
            if *last != c {
                println!("WMTOR EXIT {c}");
                flush();
                *last = c;
            }
        }
    }
}

const VER: u8 = 0x05;

async fn serve(mut sock: TcpStream, client: Arc<TorClient<tor_rtcompat::PreferredRuntime>>, user: String, pass: String, prefs: StreamPrefs, exits: Arc<Exits>) -> Result<()> {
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
    let mut stream = match client.connect_with_prefs((host.as_str(), port), &prefs).await {
        Ok(s) => s,
        Err(e) => {
            println!("WMTOR no stream: {}", e.report()); // without the site's name
            flush();
            reply(&mut sock, 0x05).await?;
            return Ok(());
        }
    };
    exits.tell(&stream);
    reply(&mut sock, 0x00).await?;

    tokio::io::copy_bidirectional(&mut sock, &mut stream).await.ok();
    Ok(())
}

async fn reply(sock: &mut TcpStream, code: u8) -> Result<()> {
    // Reply with a zero bound address; clients do not use it here.
    sock.write_all(&[VER, code, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await?;
    Ok(())
}
