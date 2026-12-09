#!/usr/bin/env python3
"""Local fake GitHub-releases server for the in-app server update (release QA case DB-10).

Python 3 stdlib only; `init` shells out to `openssl`, `keytool` and `java`.

  fake_release_server.py init  <dir>
  fake_release_server.py serve <dir> --version 9.9.9 --jar pos-server.jar [--apk app.apk] [--port 8443]
                               [--channel public|private] [--bad-checksum] [--no-sums] [--no-jar]
                               [--no-zip] [--no-redirect] [--latest-status 500] [--asset-status 404]

Why it exists: UpdateSourceValidator (never weakened) refuses http, raw IPs and localhost/.local/.internal.
A name under `.test` passes it, so the rig server is pointed at https://releases.zenbon-qa.test:<port>, which
two JVM system properties (printed by `init`) resolve to 127.0.0.1 and trust:
  -Djdk.net.hosts.file=<dir>/hosts            name -> 127.0.0.1  (REPLACES the system hosts lookup, see `init`)
  -Djavax.net.ssl.trustStore=<dir>/truststore.p12   JDK cacerts + the throwaway QA CA

The server mimics exactly what GithubReleaseClient asks for:
  GET /repos/<owner>/<repo>/releases/latest          release JSON (tag v<version>, assets with id/name/size)
  GET /repos/<owner>/<repo>/releases/assets/<id>     Accept: application/octet-stream -> 302 to /storage/<id>
                                                     (like GitHub's signed-storage hop) or the bytes directly
  GET /storage/<id>                                  the bytes; honours `Range: bytes=a-b` with 206 + Content-Range
Every request line is logged to stdout, with whether an Authorization header was present (never its value).
"""
import argparse
import hashlib
import http.server
import io
import json
import os
import re
import shutil
import ssl
import subprocess
import sys
import tempfile
import zipfile

HOST = "releases.zenbon-qa.test"
# Mirrors UpdateChannel.kt (platform/server/.../features/update/domain/models/UpdateChannel.kt).
CHANNELS = {
    "public": ("DDZzzzz12", "zenbon-pos", "PUBLIC"),
    "private": ("DDZzzzz12", "POS-KMP", "PRIVATE"),
}
STOREPASS = "changeit"  # the JDK's cacerts password; the copy keeps it


def run(cmd, **kw):
    r = subprocess.run(cmd, capture_output=True, text=True, **kw)
    if r.returncode != 0:
        sys.exit(f"command failed: {' '.join(cmd)}\n{r.stdout}\n{r.stderr}")
    return r.stdout


def java_home():
    out = subprocess.run(["java", "-XshowSettings:properties", "-version"], capture_output=True, text=True)
    m = re.search(r"java\.home = (\S+)", out.stdout + out.stderr)
    if not m:
        sys.exit("cannot determine java.home from `java -XshowSettings:properties`")
    return m.group(1)


def opts_for(d):
    d = os.path.abspath(d)
    return (f"-Djdk.net.hosts.file={d}/hosts -Djavax.net.ssl.trustStore={d}/truststore.p12 "
            f"-Djavax.net.ssl.trustStorePassword={STOREPASS}")


def cmd_init(a):
    d = os.path.abspath(a.dir)
    if " " in d:
        sys.exit("the directory must not contain spaces (JAVA_TOOL_OPTIONS is split on spaces)")
    os.makedirs(d, exist_ok=True)
    p = lambda n: os.path.join(d, n)
    run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "30", "-subj", "/CN=ZenBon QA CA",
         "-keyout", p("ca.key"), "-out", p("ca.crt"),
         "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "keyUsage=critical,keyCertSign,cRLSign"])
    run(["openssl", "req", "-newkey", "rsa:2048", "-nodes", "-subj", f"/CN={HOST}",
         "-keyout", p("server.key"), "-out", p("server.csr")])
    with open(p("san.ext"), "w") as f:
        f.write(f"subjectAltName=DNS:{HOST}\nbasicConstraints=CA:FALSE\nextendedKeyUsage=serverAuth\n"
                "keyUsage=digitalSignature,keyEncipherment\n")
    run(["openssl", "x509", "-req", "-in", p("server.csr"), "-CA", p("ca.crt"), "-CAkey", p("ca.key"),
         "-CAcreateserial", "-days", "30", "-extfile", p("san.ext"), "-out", p("server.crt")])
    # `jdk.net.hosts.file` REPLACES the system name service: any name missing from the file fails to resolve.
    # So the file also carries localhost (the embedded Postgres / JDBC / health checks use it). Real GitHub is
    # deliberately unreachable from a JVM started with these options.
    with open(p("hosts"), "w") as f:
        f.write(f"127.0.0.1 {HOST}\n127.0.0.1 localhost\n::1 localhost\n")
    cacerts = os.path.join(java_home(), "lib", "security", "cacerts")
    if not os.path.isfile(cacerts):
        sys.exit(f"JDK cacerts not found at {cacerts}")
    shutil.copyfile(cacerts, p("truststore.p12"))
    run(["keytool", "-importcert", "-noprompt", "-alias", "zenbon-qa-ca", "-file", p("ca.crt"),
         "-keystore", p("truststore.p12"), "-storepass", STOREPASS])
    print(f"initialised {d}\n")
    print("JAVA_TOOL_OPTIONS (set it ONLY on the command that starts the rig server, not shell-wide:")
    print("the hosts file breaks every other hostname, e.g. Gradle downloads in the same shell):\n")
    print(f'  JAVA_TOOL_OPTIONS="{opts_for(d)}"\n')
    print("update settings (owner token with UPDATE_MANAGE), then check/stage/apply:\n")
    print(f'  PUT $QA_BASE/api/update/settings  {{"channel":"PUBLIC","apiBaseUrl":"https://{HOST}:8443","autoApply":false}}\n')
    print(f"curl needs:  --cacert {p('ca.crt')} --resolve {HOST}:8443:127.0.0.1")


def sha256(path_or_bytes):
    h = hashlib.sha256()
    if isinstance(path_or_bytes, bytes):
        h.update(path_or_bytes)
    else:
        with open(path_or_bytes, "rb") as f:
            for chunk in iter(lambda: f.read(1 << 20), b""):
                h.update(chunk)
    return h.hexdigest()


def build_assets(a):
    """Returns a list of dicts {id,name,data|path,size}. Names follow the client/stager predicates."""
    v = a.version
    assets = []

    def add(name, *, data=None, path=None):
        size = len(data) if data is not None else os.path.getsize(path)
        assets.append({"id": 1000 + len(assets) + 1, "name": name, "data": data, "path": path, "size": size,
                       "sha": sha256(data if data is not None else path)})

    zip_name = f"zenbon-pos-server-v{v}.zip"  # GithubReleaseClient.isServerArchive: *.zip + "server" (REQUIRED)
    jar_name = f"pos-server-{v}.jar"          # isServerJar: *.jar + "pos-server" (preferred, streamed)
    if not a.no_zip:
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as z:
            z.write(a.jar, "zenbon-pos-server/pos-server.jar")  # UpdateApplier picks the entry by basename
        add(zip_name, data=buf.getvalue())
    if not a.no_jar:
        add(jar_name, path=a.jar)
    apk_name = None
    if a.apk:
        apk_name = f"zenbon-pos-{v}.apk"  # isAndroidApk: *.apk, the only one
        add(apk_name, path=a.apk)
        add("android-client.json", data=json.dumps({"versionCode": a.apk_version_code, "versionName": v}).encode())
    if not a.no_sums:
        lines = []
        for x in assets:
            if x["name"].lower().endswith((".zip", ".jar", ".apk")):
                digest = x["sha"]
                if a.bad_checksum:
                    digest = ("0" if digest[0] != "0" else "1") + digest[1:]
                lines.append(f"{digest}  {x['name']}")
        add("SHA256SUMS", data=("\n".join(lines) + "\n").encode())
    return assets


def cmd_serve(a):
    d = os.path.abspath(a.dir)
    for need in ("server.crt", "server.key"):
        if not os.path.isfile(os.path.join(d, need)):
            sys.exit(f"{need} missing in {d} - run `init` first")
    a.jar = os.path.abspath(a.jar)
    if not os.path.isfile(a.jar):
        sys.exit(f"jar not found: {a.jar}")
    if a.apk:
        a.apk = os.path.abspath(a.apk)
    owner, repo, chan = CHANNELS[a.channel]
    assets = build_assets(a)
    by_id = {x["id"]: x for x in assets}
    base = f"https://{HOST}:{a.port}"
    release = {
        "tag_name": f"v{a.version}", "name": f"ZenBon {a.version} (QA fake)", "draft": False, "prerelease": False,
        "body": f"Fake release {a.version} served by fake_release_server.py",
        "assets": [{"id": x["id"], "name": x["name"], "size": x["size"]} for x in assets],
    }
    latest_path = f"/repos/{owner}/{repo}/releases/latest"
    asset_re = re.compile(rf"^/repos/{re.escape(owner)}/{re.escape(repo)}/releases/assets/(\d+)$")

    class H(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            pass

        def note(self, status, extra=""):
            auth = "auth=yes" if self.headers.get("Authorization") else "auth=no"
            rng = f" range={self.headers['Range']}" if self.headers.get("Range") else ""
            print(f'{self.command} {self.path} -> {status} {auth}{rng} {extra}'.rstrip(), flush=True)

        def reply(self, status, body=b"", ctype="application/json", headers=None):
            self.send_response(status)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
            for k, val in (headers or {}).items():
                self.send_header(k, val)
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)
            self.note(status)

        def send_asset(self, x):
            if a.asset_status:
                return self.reply(a.asset_status, b"{}")
            size = x["size"]
            start, end, status = 0, size - 1, 200
            m = re.match(r"bytes=(\d+)-(\d*)$", self.headers.get("Range", ""))
            if m:
                start = int(m.group(1))
                end = min(int(m.group(2)) if m.group(2) else size - 1, size - 1)
                if start > end:
                    return self.reply(416, b"", headers={"Content-Range": f"bytes */{size}"})
                status = 206
            length = end - start + 1
            self.send_response(status)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(length))
            if status == 206:
                self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            self.end_headers()
            if self.command != "HEAD":
                if x["data"] is not None:
                    self.wfile.write(x["data"][start:end + 1])
                else:
                    with open(x["path"], "rb") as f:
                        f.seek(start)
                        left = length
                        while left > 0:
                            chunk = f.read(min(1 << 20, left))
                            if not chunk:
                                break
                            self.wfile.write(chunk)
                            left -= len(chunk)
            self.note(status, f"({x['name']})")

        def do_HEAD(self):
            self.do_GET()

        def do_GET(self):
            path = self.path.split("?")[0]
            if path == latest_path:
                if a.latest_status:
                    return self.reply(a.latest_status, b"{}")
                return self.reply(200, json.dumps(release).encode())
            m = asset_re.match(path)
            if m:
                x = by_id.get(int(m.group(1)))
                if not x:
                    return self.reply(404, b"{}")
                if a.no_redirect:
                    return self.send_asset(x)
                return self.reply(302, b"", headers={"Location": f"{base}/storage/{x['id']}?sig=qa"})
            m = re.match(r"^/storage/(\d+)$", path)
            if m and int(m.group(1)) in by_id:
                return self.send_asset(by_id[int(m.group(1))])
            self.reply(404, b"{}")

    srv = http.server.ThreadingHTTPServer(("127.0.0.1", a.port), H)
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(os.path.join(d, "server.crt"), os.path.join(d, "server.key"))
    srv.socket = ctx.wrap_socket(srv.socket, server_side=True)
    print(f"fake releases for {chan} ({owner}/{repo}) at {base}  version {a.version}", flush=True)
    for x in assets:
        print(f"  asset {x['id']}  {x['name']}  {x['size']} bytes  sha256 {x['sha'][:16]}...", flush=True)
    if a.bad_checksum:
        print("  TOGGLE bad-checksum: SHA256SUMS digests are wrong", flush=True)
    if a.no_sums:
        print("  TOGGLE no-sums: no SHA256SUMS asset", flush=True)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    i = sub.add_parser("init")
    i.add_argument("dir")
    i.set_defaults(fn=cmd_init)
    s = sub.add_parser("serve")
    s.add_argument("dir")
    s.add_argument("--version", required=True, help="x.y.z, must be newer than the rig server's version")
    s.add_argument("--jar", required=True, help="file served as pos-server-<v>.jar and zipped into the server archive")
    s.add_argument("--apk")
    s.add_argument("--apk-version-code", type=int, default=999999)
    s.add_argument("--port", type=int, default=8443)
    s.add_argument("--channel", choices=sorted(CHANNELS), default="public")
    s.add_argument("--bad-checksum", action="store_true", help="publish wrong SHA-256 digests")
    s.add_argument("--no-sums", action="store_true", help="publish no SHA256SUMS asset")
    s.add_argument("--no-jar", action="store_true", help="publish no bare jar (forces the zip path)")
    s.add_argument("--no-zip", action="store_true", help="publish no server archive (client reports 'no server archive')")
    s.add_argument("--no-redirect", action="store_true", help="answer the asset API with the bytes instead of a 302")
    s.add_argument("--latest-status", type=int, default=0, help="answer releases/latest with this HTTP status")
    s.add_argument("--asset-status", type=int, default=0, help="answer every asset download with this HTTP status")
    s.set_defaults(fn=cmd_serve)
    a = ap.parse_args()
    a.fn(a)


if __name__ == "__main__":
    main()
