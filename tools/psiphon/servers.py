#!/usr/bin/env python3
"""Psiphon's public list of servers, put into the APK: the first connection then
does not wait for a download that may be blocked. Its signature is checked.
  servers.py <file to write>"""
import base64, hashlib, json, pathlib, re, subprocess, sys, tempfile, urllib.request, zlib

ROOT = pathlib.Path(__file__).resolve().parents[2]
src = (ROOT / "engine/src/main/kotlin/app/wm/core/Psiphon.kt").read_text()
url = re.search(r'SERVER_LIST = "([^"]+)"', src)[1]
key = "".join(re.findall(r'"([^"]+)"', re.search(r"LIST_KEY =(.*?)\n\n", src, re.S)[1]))

packed = urllib.request.urlopen(url, timeout=60).read()
d = json.loads(zlib.decompress(packed))
assert base64.b64decode(d["signingPublicKeyDigest"]) == hashlib.sha256(key.encode()).digest(), "another key"
with tempfile.TemporaryDirectory() as t:
    t = pathlib.Path(t)
    (t / "key").write_bytes(base64.b64decode(key))
    (t / "sig").write_bytes(base64.b64decode(d["signature"]))
    (t / "data").write_bytes(d["data"].encode())
    subprocess.run(["openssl", "dgst", "-sha256", "-verify", t / "key", "-keyform", "DER", "-signature", t / "sig", t / "data"], check=True)
lines = [l for l in d["data"].splitlines() if re.fullmatch(r"[0-9a-f]{100,}", l)]
assert len(lines) >= 5, f"only {len(lines)} servers"
out = pathlib.Path(sys.argv[1])
out.parent.mkdir(parents=True, exist_ok=True)
out.write_text("\n".join(lines) + "\n")
kinds = {}
for l in lines:
    m = re.search(rb"\{.*", bytes.fromhex(l), re.S)
    for c in json.loads(m[0]).get("capabilities", []) if m else []:
        kinds[c] = kinds.get(c, 0) + 1
print(f"{len(lines)} servers, {len(packed)} bytes packed; they can:", kinds)
