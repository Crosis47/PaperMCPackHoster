"""Run the pack-hosting smoke baseline in fresh loopback-only Paper instances."""

import argparse
import hashlib
import io
import json
import os
import select
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
from collections import Counter
from contextlib import ExitStack, contextmanager
from http.server import BaseHTTPRequestHandler, HTTPServer, ThreadingHTTPServer
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import ProxyHandler, build_opener
from uuid import UUID
from zipfile import ZipFile, ZipInfo


HERE = Path(__file__).resolve().parent
LOOPBACK = "127.0.0.1"
HTTP = build_opener(ProxyHandler({}))


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def free_port(reservations, kind=socket.SOCK_STREAM):
    listener = reservations.enter_context(socket.socket(socket.AF_INET, kind))
    listener.bind((LOOPBACK, 0))
    return listener.getsockname()[1]


def archive(entries):
    data = io.BytesIO()
    with ZipFile(data, "w") as zipped:
        for name, content in entries.items():
            zipped.writestr(ZipInfo(name), content)
    return data.getvalue()


def java_pack(label):
    return archive({
        "pack.mcmeta": json.dumps({"pack": {
            "description": label, "min_format": 1, "max_format": 999,
        }}),
        "assets/test.txt": label,
    })


def manifest(number, label, kind="resources"):
    return json.dumps({
        "format_version": 2,
        "header": {
            "name": label, "description": label, "uuid": str(UUID(int=number)),
            "version": [1, 0, 0], "min_engine_version": [1, 20, 0],
        },
        "modules": [{"type": kind, "uuid": str(UUID(int=100 + number)), "version": [1, 0, 0]}],
    })


def put(path, content):
    path.parent.mkdir(parents=True, exist_ok=True)
    if isinstance(content, bytes):
        path.write_bytes(content)
    else:
        path.write_text(content, encoding="utf-8")


def bedrock_inputs(plugins, port, webrtc_port):
    exports = plugins / "PackFixture/resource-packs"
    local = plugins / "PaperMCPackHoster/packs"
    geyser = plugins / "Geyser-Spigot"
    for path, number, label, prefix, kind in [
        (exports / "first.MCPACK", 1, "From enabled exporter", "", "resources"),
        (local / "nested.zip", 2, "Nested", "nested/", "resources"),
        (geyser / "packs/existing.mcpack", 3, "Geyser original", "", "resources"),
        (exports / "duplicate.mcpack", 3, "Ignore duplicate", "", "resources"),
        (exports / "behavior.mcpack", 5, "Ignore behavior", "", "data"),
    ]:
        put(path, archive({prefix + "manifest.json": manifest(number, label, kind),
                           prefix + "test.txt": label}))
    put(exports / "first.MCPACK.key", "fixture-content-key")
    put(exports / "bad.mcpack", b"not a zip")
    put(local / "unpacked/manifest.json", manifest(4, "Unpacked"))
    put(geyser / "config.yml", f"""config-version: 12
bedrock:
  address: {LOOPBACK}
  port: {port}
  webrtc-port: {webrtc_port}
  transport: both
  clone-remote-port: false
  signaling:
    stun-discovery: false
java:
  auth-type: offline
gameplay:
  force-resource-packs: true
  enable-integrated-pack: false
advanced:
  bedrock:
    validate-bedrock-login: false
notify-on-new-bedrock-update: false
""")
    return exports / "first.MCPACK"


def compile_probe(args, root, source, libraries):
    classpath = os.pathsep.join(map(str, (root, *libraries)))
    result = subprocess.run(
        [args.javac, "-cp", classpath, "-d", root, HERE / f"{source}.java"],
        capture_output=True, text=True, timeout=60,
    )
    require(result.returncode == 0, f"{source} compilation failed:\n{result.stderr}")
    return classpath


def paper_libraries(args, root):
    libs = root / "probe-libs"
    libs.mkdir()
    with ZipFile(args.paper) as paper:
        for entry in paper.namelist():
            if entry.startswith("META-INF/libraries/") and entry.endswith(".jar"):
                with paper.open(entry) as source, (libs / Path(entry).name).open("xb") as dest:
                    shutil.copyfileobj(source, dest)
    return libs / "*"


def prepare_bedrock(args, root, plugins):
    compile_probe(args, root, "PackFixture", [args.geyser, paper_libraries(args, root)])
    with ZipFile(plugins / "PackFixture.jar", "w") as fixture:
        fixture.write(root / "PackFixture.class", "PackFixture.class")
        fixture.writestr("plugin.yml", """name: PackFixture
version: '1'
main: PackFixture
api-version: '26.3'
depend: [Geyser-Spigot, PaperMCPackHoster]
""")


def prepare_java_offers(args, root, plugins):
    patch = subprocess.run([args.java, "-Dpaperclip.patchonly=true", "-jar", args.paper],
                           cwd=root, capture_output=True, text=True, timeout=60)
    require(patch.returncode == 0, f"Paperclip could not unpack the server:\n{patch.stderr}")
    with ZipFile(args.paper) as paper:
        _, _, version_jar = paper.read("META-INF/versions.list").decode().strip().split("\t")
    libraries = sorted((root / "libraries").rglob("*.jar"))
    compile_probe(args, root, "JavaOfferFixture", [root / "versions" / version_jar, *libraries])
    with ZipFile(plugins / "JavaOfferFixture.jar", "w") as fixture:
        for compiled in sorted(root.glob("JavaOfferFixture*.class")):
            fixture.write(compiled, compiled.name)
        fixture.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\npaperweight-mappings-namespace: mojang\r\n\r\n")
        fixture.writestr("plugin.yml", """name: JavaOfferFixture
version: '1'
main: JavaOfferFixture
api-version: '26.3'
depend: [PaperMCPackHoster]
""")
    client = root / "java-client"
    client.mkdir()
    return compile_probe(args, client, "JavaOfferProbe", [args.geyser, *libraries])


def import_origin():
    data = java_pack("Loopback import")

    class Origin(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path != "/upstream.zip":
                self.send_error(404)
                return
            self.send_response(200)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, *_args):
            pass

    return HTTPServer((LOOPBACK, 0), Origin), data


class MirrorOrigin(ThreadingHTTPServer):
    def __init__(self):
        self.data = java_pack("Controlled Java mirror")
        self.on_demand_data = java_pack("On-demand only")
        self.versions = (java_pack("Pinned version A"), java_pack("Updated version B"))
        self.version = 0
        self.race_data = java_pack("Concurrent identical Java mirrors")
        self.race = threading.Barrier(2)
        self.hits = Counter()
        self.started = {}
        self.closed = {}
        self.release = threading.Event()

        class Origin(BaseHTTPRequestHandler):
            def do_GET(handler):
                path = urlsplit(handler.path).path
                self.hits[path] += 1
                self.started.setdefault(path, time.monotonic())
                if path in ("/release", "/switch"):
                    if path == "/release":
                        self.release.set()
                    else:
                        self.version = 1
                    handler.send_response(200)
                    handler.send_header("Content-Length", "0")
                    handler.end_headers()
                    return
                data = self.data
                if path == "/on-demand.zip":
                    data = self.on_demand_data
                elif path == "/versioned.zip":
                    data = self.versions[self.version]
                elif path in ("/race-a.zip", "/race-b.zip"):
                    data = self.race_data
                    try:
                        self.race.wait(timeout=1.5)
                    except threading.BrokenBarrierError:
                        handler.send_error(503)
                        return
                if path == "/redirect.zip":
                    handler.send_response(302)
                    handler.send_header("Location", "/redirect-target.zip")
                    handler.end_headers()
                    return
                if path == "/failed.zip":
                    handler.send_error(503)
                    return
                if path != "/headers.zip":
                    handler.send_response(200)
                    size = 250 * 1024 * 1024 + 1 if path == "/oversize.zip" else len(data)
                    handler.send_header("Content-Length", str(size))
                    if path == "/personalized.zip":
                        handler.send_header("Vary", "Cookie")
                        handler.send_header("Set-Cookie", "session=fixture-private-cookie")
                        handler.send_header("Cache-Control", "private, no-store")
                    handler.end_headers()
                if path == "/oversize.zip":
                    return
                if path not in ("/hold.zip", "/body.zip", "/headers.zip", "/on-demand-slow.zip"):
                    handler.wfile.write(data)
                    return
                if path != "/headers.zip":
                    handler.wfile.write(self.data[:1])
                    handler.wfile.flush()
                until = time.monotonic() + 22
                while time.monotonic() < until:
                    if path == "/hold.zip" and self.release.is_set():
                        handler.wfile.write(self.data[1:])
                        return
                    readable, _, _ = select.select([handler.connection], [], [], 0.02)
                    if readable:
                        try:
                            if handler.connection.recv(1):
                                continue
                        except ConnectionResetError:
                            pass
                        self.closed[path] = time.monotonic()
                        return

            def log_message(self, *_args):
                pass

        super().__init__((LOOPBACK, 0), Origin)

    def url(self, path):
        return f"http://{LOOPBACK}:{self.server_port}{path}"


def download_route(port, identity, expected, public_url=""):
    pack_id = UUID(bytes=hashlib.md5(identity.encode()).digest(), version=3)
    digest = hashlib.sha1(expected).hexdigest()
    base_path = urlsplit(public_url).path.rstrip("/")
    return f"http://{LOOPBACK}:{port}{base_path}/packs/{pack_id}/{digest}.zip"


def eventually(check, label, timeout=5):
    deadline = time.monotonic() + timeout
    while not check():
        require(time.monotonic() < deadline, f"Timed out waiting for {label}")
        time.sleep(0.05)


def http_status(url):
    try:
        with HTTP.open(url, timeout=2) as response:
            return response.status
    except HTTPError as error:
        error.close()
        return error.code


def check_http(port, label, identity, expected, public_url="", wait=False):
    route = download_route(port, identity, expected, public_url)
    if wait:
        eventually(lambda: http_status(route) == 200, label)
    digest = hashlib.sha1(expected).hexdigest()
    with HTTP.open(route, timeout=5) as response:
        received = response.read()
    require(received == expected, f"{label} HTTP archive bytes differed")
    require(hashlib.sha1(received).hexdigest() == digest, f"{label} HTTP SHA-1 differed")
    try:
        with HTTP.open(route.removesuffix(digest + ".zip") + "0" * 40 + ".zip", timeout=5):
            raise RuntimeError(f"{label} served a route with the wrong SHA-1")
    except HTTPError as error:
        error.close()
        require(error.code == 404, f"{label} wrong SHA-1 returned HTTP {error.code}, expected 404")
    print(f"PASS {label} HTTP archive and SHA-1 {digest}", flush=True)
    if public_url:
        path = urlsplit(route).path.removeprefix(urlsplit(public_url).path.rstrip("/"))
        return public_url.rstrip("/") + path
    return route


def check_http_policy(args):
    with tempfile.TemporaryDirectory(prefix="pack-http-policy-", dir=args.work_dir) as directory:
        root = Path(directory)
        path = root / "snapshot.zip"
        put(path, java_pack("Synthetic HTTP policy probe"))
        classpath = compile_probe(args, root, "PackHttpProbe", [args.plugin])
        probe = ["-cp", classpath, "crosis47.minecraft.papermcpackhoster.PackHttpProbe", path]
        for options, mode in (([], []), (["-Djdk.httpserver.maxConnections=2",
                                          "-Dsun.net.httpserver.maxReqTime=2"], ["jdk-limits"])):
            result = subprocess.run([args.java, *options, *probe, *mode], cwd=root, timeout=35)
            require(result.returncode == 0, f"HTTP policy probe failed ({result.returncode})")


def stop(process):
    if process.poll() is not None:
        raise RuntimeError(f"Paper exited before the stop command (exit {process.returncode})")
    try:
        process.stdin.write(b"stop\n")
        process.stdin.flush()
        process.wait(timeout=20)
    except (OSError, subprocess.TimeoutExpired) as error:
        reason = ("Paper did not stop within 20 seconds" if isinstance(error, subprocess.TimeoutExpired)
                  else f"Could not stop Paper through its console: {error}")
        if process.poll() is None:
            try:
                process.kill()
                process.wait()
            except OSError as cleanup_error:
                raise RuntimeError(f"{reason}; forced cleanup failed: {cleanup_error}") from error
            raise RuntimeError(f"{reason}; forcibly killed Paper (exit {process.returncode})") from error
        raise RuntimeError(f"{reason}; Paper exited with code {process.returncode}") from error
    require(process.returncode == 0, f"Paper exited with code {process.returncode} after the stop command")


@contextmanager
def paper_shutdown(process):
    try:
        yield
    except BaseException:
        try:
            stop(process)
        except RuntimeError as error:
            print(f"Paper cleanup: {error}", file=sys.stderr, flush=True)
        raise
    else:
        stop(process)


def await_server(process, console, bedrock, rejected_prefix=False, local_packs=1):
    deadline = time.monotonic() + 150
    while time.monotonic() < deadline:
        log = console.read_text(encoding="utf-8", errors="replace")
        require(process.poll() is None, f"Paper exited during startup ({process.returncode})")
        if 'For help, type "help"' in log:
            if rejected_prefix:
                require("public-url path must use unreserved URL characters" in log,
                        "expected startup rejection of escaped public-url")
                require("local Java resource pack(s) over HTTP" not in log, "invalid public-url started serving")
                return log
            require(f"Serving {local_packs} local Java resource pack(s)" in log, "Unexpected local Java HTTP routes")
            if not bedrock:
                return log
            require("Could not enable Geyser resource pack staging" not in log,
                    "PaperMCPackHoster could not enable Geyser staging")
            if "GEYSER_PACK_REGISTRY_PASS" in log and f"Started Geyser on {LOOPBACK}:" in log:
                return log
            if "[PackFixture]" in log and "AssertionError" in log:
                raise RuntimeError("PackFixture registry assertions failed")
        time.sleep(0.25)
    raise RuntimeError("Timed out waiting for Paper startup or the Geyser registry check")


def start_paper(args, root, scratch, output):
    # Closing stdin must not retry a failed stop write.
    return subprocess.Popen(
        [args.java, "-Xms512m", "-Xmx1600m", "-Dterminal.jline=false",
         "-Dterminal.ansi=false", f"-Djava.io.tmpdir={scratch}", "-jar", args.paper, "--nogui"],
        cwd=root, stdin=subprocess.PIPE, stdout=output, stderr=subprocess.STDOUT, bufsize=0,
    )


def check_rejected_prefix(args, root, scratch, console, http_port):
    with console.open("wb") as output, start_paper(args, root, scratch, output) as process:
        with paper_shutdown(process):
            await_server(process, console, False, rejected_prefix=True)
            with socket.socket() as client:
                client.settimeout(2)
                require(client.connect_ex((LOOPBACK, http_port)) != 0, "invalid prefix opened the HTTP port")
            require(not any(scratch.glob("papermc-pack-hoster-*")), "invalid prefix left temporary archives")
    print("PASS Paper rejected an escaped public-url before binding or creating snapshots", flush=True)


def run_java_probe(args, root, scratch, java_classpath, *probe_args, timeout=90):
    result = subprocess.run(
        [args.java, "--enable-native-access=ALL-UNNAMED", f"-Djava.io.tmpdir={scratch}",
         "-cp", java_classpath, "JavaOfferProbe", *probe_args], cwd=root / "java-client", timeout=timeout,
    )
    require(result.returncode == 0, f"Java offer probe failed ({result.returncode})")


def exercise_mirrors(args, root, scratch, java_classpath, java_port, http_port, origin, upstream, local, mode):
    digest = hashlib.sha1(origin.data).hexdigest()
    identity = "ServerPackHost:url:"
    local_url = "-" if local is None else check_http(http_port, "Local pack while mirrors are pending",
                                                       "ServerPackHost:ServerPackHost/java.zip", local)

    def probe(config_url, config_hash, *offers):
        actions = [part for action in offers for part in action]
        run_java_probe(args, root, scratch, java_classpath, str(java_port), local_url, config_url,
                       "mirror", config_hash, *actions, timeout=25)

    def offer(url, expected_url, expected_hash="", pin=""):
        return ("offer", url, pin, expected_url, expected_hash)

    def snapshots():
        return list(scratch.glob("papermc-pack-hoster-*/remote-*.zip"))

    if local is None:
        mirror = origin.url("/upstream.zip")
        hosted = check_http(http_port, "Remote-only mirror", identity + mirror, origin.data, wait=True)
        wrong_hash = "f" * 40
        require(http_status(download_route(http_port, identity + upstream, origin.data)) == 404,
                "hash-mismatched server pack was published")
        eventually(lambda: "/body.zip" in origin.started, "held download before plugin disable")
        require(any(scratch.glob("papermc-pack-hoster-*/remote-*.zip")), "expected remote snapshots before disable")
        disabled_at = time.monotonic()
        probe(upstream, wrong_hash, offer(mirror, hosted, digest), ("disable",))
        eventually(lambda: "/body.zip" in origin.closed, "transport cancellation on plugin disable", timeout=3)
        cancellation = origin.closed["/body.zip"] - disabled_at
        require(0 <= cancellation < 8, "origin did not close within the disable test window")
        eventually(lambda: not any(scratch.glob("papermc-pack-hoster-*")), "snapshot cleanup on plugin disable", timeout=3)
        with socket.socket() as client:
            client.settimeout(2)
            require(client.connect_ex((LOOPBACK, http_port)) != 0, "HTTP listener remained open after plugin disable")
        print(f"PASS remote-only mirror, configured hash mismatch and disable cleanup "
              f"({cancellation:.2f}s including probe login)", flush=True)
        return

    if mode == "opt-in":
        hosted = check_http(http_port, "Configured startup mirror with opt-in", identity + upstream, origin.data, wait=True)
        on_demand = origin.url("/on-demand.zip")
        on_demand_route = download_route(http_port, identity + on_demand, origin.on_demand_data)
        on_demand_hash = hashlib.sha1(origin.on_demand_data).hexdigest()
        versioned = origin.url("/versioned.zip")
        version_a, version_b = origin.versions
        version_route = download_route(http_port, identity + versioned, version_a)
        version_hash = hashlib.sha1(version_a).hexdigest()
        slow = origin.url("/on-demand-slow.zip")
        personalized = origin.url("/personalized.zip")
        with_query = origin.url("/query.zip?signature=fixture-private-query")
        unlisted = origin.url("/unlisted.zip")
        race_a, race_b = (origin.url(f"/race-{name}.zip") for name in ("a", "b"))
        race_paths = [download_route(http_port, identity + url, origin.race_data) for url in (race_a, race_b)]

        probe(hosted, digest, offer(on_demand, on_demand_route, on_demand_hash),
              offer(on_demand, on_demand_route, on_demand_hash),
              offer(on_demand, on_demand_route, on_demand_hash, on_demand_hash), offer(on_demand, on_demand),
              offer(versioned, version_route, version_hash, version_hash), ("get", origin.url("/switch")),
              offer(versioned, versioned), offer(versioned, version_route, version_hash, version_hash),
              offer(with_query, with_query), offer(unlisted, unlisted), offer(personalized, personalized),
              ("race", race_a, race_b, *race_paths, hashlib.sha1(origin.race_data).hexdigest()), offer(slow, slow))

        check_http(http_port, "Previously published URL-only route after a pin", identity + on_demand, origin.on_demand_data)
        check_http(http_port, "Pinned version A after origin changes", identity + versioned, version_a)
        require(origin.hits["/on-demand.zip"] == origin.hits["/versioned.zip"] == 1,
                "cached, pinned or excluded offers caused an unexpected fetch")
        with HTTP.open(versioned, timeout=2) as response:
            require(response.read() == version_b, "the fixture origin did not change to version B")
        require(origin.hits["/query.zip"] == origin.hits["/unlisted.zip"] == 0 and origin.hits["/personalized.zip"] == 1,
                "hashless on-demand source eligibility was not enforced")
        for url in (with_query, unlisted, personalized, slow):
            require(http_status(download_route(http_port, identity + url, origin.data)) == 404,
                    "ineligible response acquired a ZIP route")
        canonical = [url for url in race_paths if http_status(url) == 200]
        require(len(canonical) == 1 and origin.hits["/race-a.zip"] == origin.hits["/race-b.zip"] == 1,
                "concurrent mirrors did not reuse one canonical route after two downloads")
        with HTTP.open(canonical[0], timeout=2) as response:
            require(response.read() == origin.race_data, "canonical route changed the archived bytes")
        eventually(lambda: "/on-demand-slow.zip" in origin.closed, "on-demand body cancellation", timeout=3)
        require(origin.closed["/on-demand-slow.zip"] - origin.started["/on-demand-slow.zip"] < 4,
                "on-demand mirror did not release the original offer within its budget")
        eventually(lambda: sorted(p.read_bytes() for p in snapshots())
                   == sorted([origin.data, origin.on_demand_data, version_a, origin.race_data]),
                   "one exact snapshot per archive after duplicate and cancelled downloads")
        print("PASS opt-in source eligibility, pinned URL isolation, canonical concurrent publication and cancellation",
              flush=True)
        return

    eventually(lambda: "/hold.zip" in origin.started, "held startup mirror")
    ready_after = time.monotonic() - origin.started["/hold.zip"]
    require(ready_after < 3 and "/hold.zip" not in origin.closed, "Paper waited for the held startup mirror")
    require(http_status(download_route(http_port, identity + upstream, origin.data)) == 404,
            "partial archive already had a route")
    route = download_route(http_port, identity + upstream, origin.data)
    probe(upstream, "", offer(upstream, upstream), ("get", origin.url("/release")), ("ready", route),
          offer(upstream, route, digest))
    hosted = check_http(http_port, "Verified late mirror", identity + upstream, origin.data, wait=True)
    eventually(lambda: "/headers.zip" in origin.started, "completed aliases and failed imports")
    alias = origin.url("/alias.zip")
    failed = origin.url("/failed.zip?signature=fixture-private-query")
    redirect = origin.url("/redirect.zip")
    oversize = origin.url("/oversize.zip")
    on_demand = origin.url("/on-demand.zip")
    pinned = origin.url("/versioned.zip")
    version_hash = hashlib.sha1(origin.versions[0]).hexdigest()
    probe(hosted, digest, offer(alias, hosted, digest), offer(failed, failed), offer(redirect, redirect),
          offer(oversize, oversize), offer(on_demand, on_demand), offer(pinned, pinned, version_hash, version_hash))
    require(origin.hits["/on-demand.zip"] == origin.hits["/versioned.zip"] == 0,
            "default configuration fetched an unfamiliar producer URL")
    require(origin.hits["/hold.zip"] == 1 and origin.hits["/alias.zip"] == 1,
            "duplicate URL was downloaded or alias was not verified")
    require(origin.hits["/redirect-target.zip"] == 0, "mirror followed a redirect")
    require(http_status(download_route(http_port, identity + alias, origin.data)) == 404
            and len(snapshots()) <= 2,
            "duplicate bytes were published as a separate archive")
    eventually(lambda: "/body.zip" in origin.closed, "startup batch body cancellation", timeout=15)
    duration = origin.closed["/body.zip"] - origin.started["/hold.zip"]
    header_duration = origin.closed["/headers.zip"] - origin.started["/headers.zip"]
    require(9 <= duration <= 14 and 2 <= header_duration <= 6, "mirror deadlines did not bound the observed requests")
    require(origin.hits["/skipped.zip"] == 0 and origin.hits["/over-cap.zip"] == 0,
            "mirror queued more work after the deadline or URL cap")
    eventually(lambda: len(snapshots()) == 1, "removal of partial and duplicate snapshots")
    require(http_status(download_route(http_port, identity + origin.url("/body.zip"), origin.data)) == 404,
            "timed-out download was later published")
    print(f"PASS local readiness ({ready_after:.2f}s after held request), early/original and late/verified offers, "
          f"deduplication, failed/redirect/oversize responses, headers ({header_duration:.2f}s) "
          f"and cumulative body deadline ({duration:.2f}s)", flush=True)
    print("PASS default fetching stays off for unfamiliar URL-only and pinned offers", flush=True)


def run(args, bedrock, compression=None, mirrors=None, matching_config=False, join_handoff=False):
    mode = "Paper + Geyser/Floodgate" if bedrock else "Paper only"
    if mirrors:
        mode += f" ({mirrors})"
    elif matching_config:
        mode += " (configuration pack also exported locally)"
    elif join_handoff:
        mode += f" (two-archive join handoff, compression threshold {compression})"
    elif compression is not None:
        mode += f" (Java offers, compression threshold {compression})"
    print(f"Running {mode}", flush=True)
    public_url = "https://[::1]/cdn/Pack_assets~/" if compression == 1 and not mirrors and not join_handoff else ""
    if mirrors or matching_config:
        origin = MirrorOrigin()
        imported = origin.data
    else:
        origin, imported = import_origin()
    with origin, tempfile.TemporaryDirectory(prefix="pack-hoster-smoke-", dir=args.work_dir) as directory:
        root = Path(directory)
        scratch = root / "tmp"
        scratch.mkdir()
        plugins = root / "plugins"
        plugins.mkdir()
        shutil.copyfile(args.plugin, plugins / "PaperMCPackHoster.jar")
        if args.mojang_server:
            with ZipFile(args.paper) as paper:
                digest, _, name = paper.read("META-INF/download-context").decode().strip().split("\t")
            require(sha256(args.mojang_server) == digest, "Mojang server JAR does not match Paper")
            (root / "cache").mkdir()
            shutil.copyfile(args.mojang_server, root / "cache" / Path(name).name)
        with ExitStack() as reservations:
            java_port = free_port(reservations)
            http_port = free_port(reservations)
            if bedrock:
                bedrock_port = free_port(reservations, socket.SOCK_DGRAM)
                signaling = reservations.enter_context(socket.socket(socket.AF_INET, socket.SOCK_STREAM))
                signaling.bind((LOOPBACK, bedrock_port))
                webrtc_port = free_port(reservations, socket.SOCK_DGRAM)
                shutil.copyfile(args.geyser, plugins / "Geyser-Spigot.jar")
                shutil.copyfile(args.floodgate, plugins / "floodgate.jar")
                expected_bedrock = bedrock_inputs(plugins, bedrock_port, webrtc_port)
                prepare_bedrock(args, root, plugins)
            owner = "PackFixture" if bedrock else "ServerPackHost"
            source = "PackFixture/resource-packs" if bedrock else "PaperMCPackHoster/packs"
            local = None if mirrors == "remote-only" else java_pack("Discovered Java pack")
            if local is not None:
                put(plugins / source / "java.zip", local)
            if join_handoff:
                second = java_pack("Second Java join pack")
                put(plugins / source / "second.zip", second)
            upstream_path = "/upstream.zip"
            config_hash = hashlib.sha1(imported).hexdigest() if compression != -1 else ""
            remote_paths = []
            if matching_config:
                config_hash = hashlib.sha1(local).hexdigest()
            elif mirrors == "opt-in":
                config_hash = ""
            elif mirrors == "readiness":
                upstream_path = "/hold.zip?signature=fixture-private-query"
                config_hash = ""
                remote_paths = [upstream_path, "/alias.zip", "/alias.zip", "/failed.zip?signature=fixture-private-query",
                                "/redirect.zip", "/oversize.zip", "/headers.zip", "/body.zip", "/skipped.zip", "/over-cap.zip"]
            elif mirrors == "remote-only":
                upstream_path = "/wrong-hash.zip"
                config_hash = "f" * 40
                remote_paths = ["/upstream.zip", "/body.zip"]
            upstream = f"http://{LOOPBACK}:{origin.server_port}{upstream_path}"
            java_properties = "" if compression is None else f"""white-list=false
resource-pack-id={UUID(int=26)}
network-compression-threshold={compression}
"""
            put(root / "eula.txt", "eula=true\n")
            put(root / "server.properties", f"""server-ip={LOOPBACK}
server-port={java_port}
online-mode=false
enable-query=false
enable-rcon=false
level-type=minecraft:flat
allow-nether=false
view-distance=2
simulation-distance=2
resource-pack={upstream}
resource-pack-sha1={config_hash}
{java_properties}""")
            config = plugins / "PaperMCPackHoster/config.yml"
            listener_config = f"port: {http_port}\nbind-address: {LOOPBACK}\nrequired: true\n"
            if remote_paths:
                listener_config += "remote-packs:\n" + "".join(f"  - '{origin.url(path)}'\n" for path in remote_paths)
            if mirrors == "opt-in":
                trusted = ("/on-demand.zip", "/on-demand-slow.zip", "/versioned.zip", "/personalized.zip",
                           "/query.zip?signature=fixture-private-query", "/race-a.zip", "/race-b.zip")
                listener_config += "mirror-on-demand: true\non-demand-url-only-packs:\n"
                listener_config += "".join(f"  - '{origin.url(path)}'\n" for path in trusted)
            put(config, listener_config + f"public-url: '{public_url}'\n")
        console = root / "console.log"
        thread = threading.Thread(target=origin.serve_forever)
        thread.start()
        try:
            if public_url:
                try:
                    put(config, listener_config + "public-url: 'https://[::1]/cdn%2Fassets/'\n")
                    check_rejected_prefix(args, root, scratch, console, http_port)
                finally:
                    put(config, listener_config + f"public-url: '{public_url}'\n")
            with console.open("wb") as output:
                if compression is not None:
                    java_classpath = prepare_java_offers(args, root, plugins)
                with start_paper(args, root, scratch, output) as process:
                    with paper_shutdown(process):
                        log = await_server(process, console, bedrock, local_packs=int(local is not None) + join_handoff)
                        for line in log.splitlines():
                            if any(marker in line for marker in (
                                "This server is running Paper version", "Loading Geyser version",
                                "Enabling floodgate v",
                            )):
                                print(line, flush=True)
                        if mirrors:
                            exercise_mirrors(args, root, scratch, java_classpath, java_port, http_port,
                                             origin, upstream, local, mirrors)
                            log = console.read_text(encoding="utf-8", errors="replace")
                            require(all(secret not in log for secret in ("fixture-private-query", "fixture-private-cookie")),
                                    "mirror logs exposed a fixture secret")
                            if mirrors == "readiness":
                                require("Java mirrors are limited to the first 8 distinct URLs" in log,
                                        "mirror URL cap was not enforced")
                        else:
                            local_url = check_http(http_port, "Discovered Java pack", f"ServerPackHost:{owner}/java.zip",
                                                   local, public_url)
                            if matching_config:
                                import_url = local_url
                            else:
                                import_url = check_http(http_port, "Imported Java pack", f"ServerPackHost:url:{upstream}",
                                                        imported, public_url, wait=True)
                        if compression is not None and not mirrors:
                            probe_mode = "matching-config" if matching_config else ("raw" if compression == -1 else "compressed")
                            extra = [upstream] if matching_config else []
                            if join_handoff:
                                probe_mode = "join-handoff"
                                extra.append(check_http(http_port, "Second Java join pack",
                                                        f"ServerPackHost:{owner}/second.zip", second))
                            run_java_probe(args, root, scratch, java_classpath, str(java_port), local_url, import_url,
                                           probe_mode, *extra)
                            if matching_config:
                                require(origin.hits[upstream_path] == 0, "a known configured hash fetched the origin")
                                require(not any(scratch.glob("papermc-pack-hoster-*/remote-*.zip")),
                                        "a known configured hash created a second snapshot")
                                print("PASS known configured hash reused hosted bytes without a URL-only association", flush=True)
                            if join_handoff:
                                log = console.read_text(encoding="utf-8", errors="replace")
                                for player in ("JoinGap", "JoinEarly"):
                                    require(f"{player} producer failure callback for {UUID(int=100)}" in log,
                                            f"{player} lost the original producer's terminal callback")
                        if bedrock:
                            print("PASS Geyser registry eligibility, UUID precedence and .key", flush=True)
                            # Paperclip also unpacks Gson and Netty from the Mojang server bundle.
                            client = root / "bedrock-client"
                            client.mkdir()
                            classpath = compile_probe(args, client, "BedrockDownloadProbe",
                                                      [args.geyser, *sorted((root / "libraries").rglob("*.jar"))])
                            probe = subprocess.run(
                                [args.java, "--enable-native-access=ALL-UNNAMED",
                                 f"-Djava.io.tmpdir={scratch}", "-cp", classpath, "BedrockDownloadProbe",
                                 expected_bedrock, str(bedrock_port)],
                                cwd=client, timeout=40,
                            )
                            require(probe.returncode == 0, f"Bedrock download probe failed ({probe.returncode})")
                require(not any(scratch.glob("papermc-pack-hoster-*")), "Paper shutdown left temporary archives")
        except (OSError, RuntimeError, subprocess.SubprocessError) as error:
            raise RuntimeError(f"{mode}: {error}\nPaper console tail:\n"
                               + console.read_text(encoding="utf-8", errors="replace")[-7000:]) from error
        finally:
            origin.shutdown()
            thread.join()


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=("paper", "bedrock", "both"), default="both")
    parser.add_argument("--java-offers", action="store_true", help="exercise Java offers in Paper mode using --geyser as client code")
    parser.add_argument("--java", default="java")
    parser.add_argument("--javac", default="javac")
    parser.add_argument("--paper", type=Path)
    parser.add_argument("--plugin", type=Path,
                        default=HERE.parent.parent / "target/PaperMCPackHoster-0.1.0-SNAPSHOT.jar")
    parser.add_argument("--geyser", type=Path)
    parser.add_argument("--floodgate", type=Path)
    parser.add_argument("--mojang-server", type=Path, help="optional Paperclip download cache JAR")
    parser.add_argument("--work-dir", type=Path, default=HERE.parent.parent / "target",
                        help="parent for disposable servers (default: repository target directory)")
    parser.add_argument("--accept-eula", action="store_true", help="write eula=true in each disposable server")
    args = parser.parse_args()
    if args.java_offers and args.mode == "bedrock":
        parser.error("--java-offers requires Paper mode")
    common = []
    client = []
    bedrock = []
    for name in ("paper", "plugin", "geyser", "floodgate", "mojang_server"):
        path = getattr(args, name)
        if path and path.is_file():
            setattr(args, name, path.resolve())
        elif name != "mojang_server" or path:
            missing = {"geyser": client, "floodgate": bedrock}.get(name, common)
            missing.append("--" + name.replace("_", "-") + " JAR")
    for name in ("java", "javac"):
        executable = shutil.which(getattr(args, name))
        if executable:
            setattr(args, name, Path(executable).resolve())
        else:
            common.append(f"Java 25 {name} executable")
    if not args.accept_eula:
        common.append("--accept-eula")

    completed = []
    skipped = []
    for mode in ("paper", "bedrock") if args.mode == "both" else (args.mode,):
        missing = common + (client if mode == "bedrock" or args.java_offers else [])
        if mode == "bedrock":
            missing += bedrock
        if missing:
            print(f"SKIP {mode}: missing " + ", ".join(missing), flush=True)
            skipped.append(mode)
            continue
        if not completed:
            args.work_dir = args.work_dir.resolve()
            require("!" not in str(args.work_dir), "Paperclip requires a --work-dir without '!'")
            args.work_dir.mkdir(parents=True, exist_ok=True)
            version = subprocess.run([args.java, "-version"], capture_output=True, text=True,
                                     check=True, timeout=10).stderr
            require('version "25.' in version, f"Expected Java 25, found:\n{version}")
            print(version.strip(), flush=True)
            for name in ("paper", "plugin", "geyser", "floodgate", "mojang_server"):
                path = getattr(args, name)
                if path and path.is_file():
                    print(f"SHA-256 {name} {sha256(path)}", flush=True)
        if mode == "paper":
            check_http_policy(args)
        if mode == "paper" and args.java_offers:
            for compression in (1, -1):
                run(args, False, compression)
                run(args, False, compression, join_handoff=True)
            run(args, False, -1, matching_config=True)
            for mirrors in ("readiness", "remote-only", "opt-in"):
                run(args, False, 1, mirrors)
        else:
            run(args, mode == "bedrock")
        completed.append(mode)
    if not completed:
        return 77
    if skipped:
        print(f"INCOMPLETE: passed {', '.join(completed)}; skipped {', '.join(skipped)}", flush=True)
        return 3
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        sys.exit(f"FAIL {error}")
