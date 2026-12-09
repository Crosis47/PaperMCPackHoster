"""Run the pack-hosting smoke baseline in fresh loopback-only Paper instances."""

import argparse
import hashlib
import io
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib.error import HTTPError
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
    classpath = os.pathsep.join(map(str, (root, args.geyser, *libraries)))
    result = subprocess.run(
        [args.javac, "-cp", classpath, "-d", root, HERE / f"{source}.java"],
        capture_output=True, text=True, timeout=60,
    )
    require(result.returncode == 0, f"{source} compilation failed:\n{result.stderr}")
    return classpath


def prepare_bedrock(args, root, plugins):
    # Compile the fixture before startup from the API and libraries in Paperclip.
    libs = root / "probe-libs"
    libs.mkdir()
    with ZipFile(args.paper) as paper:
        for entry in paper.namelist():
            if entry.startswith("META-INF/libraries/") and entry.endswith(".jar"):
                with paper.open(entry) as source, (libs / Path(entry).name).open("xb") as dest:
                    shutil.copyfileobj(source, dest)
    compile_probe(args, root, "PackFixture", [libs / "*"])
    with ZipFile(plugins / "PackFixture.jar", "w") as fixture:
        fixture.write(root / "PackFixture.class", "PackFixture.class")
        fixture.writestr("plugin.yml", """name: PackFixture
version: '1'
main: PackFixture
api-version: '26.3'
depend: [Geyser-Spigot, PaperMCPackHoster]
""")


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


def check_http(port, label, identity, expected):
    pack_id = UUID(bytes=hashlib.md5(identity.encode()).digest(), version=3)
    digest = hashlib.sha1(expected).hexdigest()
    route = f"http://{LOOPBACK}:{port}/packs/{pack_id}/"
    with HTTP.open(route + digest + ".zip", timeout=5) as response:
        received = response.read()
    require(received == expected, f"{label} HTTP archive bytes differed")
    require(hashlib.sha1(received).hexdigest() == digest, f"{label} HTTP SHA-1 differed")
    try:
        with HTTP.open(route + "0" * 40 + ".zip", timeout=5):
            raise RuntimeError(f"{label} served a route with the wrong SHA-1")
    except HTTPError as error:
        error.close()
        require(error.code == 404, f"{label} wrong SHA-1 returned HTTP {error.code}, expected 404")
    print(f"PASS {label} HTTP archive and SHA-1 {digest}", flush=True)


def stop(process):
    if process.poll() is not None:
        return
    try:
        process.stdin.write(b"stop\n")
        process.stdin.flush()
        process.wait(timeout=20)
    except (OSError, subprocess.TimeoutExpired):
        pass
    finally:
        if process.poll() is None:
            process.kill()
            process.wait()


def await_server(process, console, bedrock):
    deadline = time.monotonic() + 150
    while time.monotonic() < deadline:
        log = console.read_text(encoding="utf-8", errors="replace")
        require(process.poll() is None, f"Paper exited during startup ({process.returncode})")
        if 'For help, type "help"' in log:
            require("Serving 2 Java resource pack(s)" in log, "Expected two Java HTTP routes")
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


def run(args, bedrock):
    mode = "Paper + Geyser/Floodgate" if bedrock else "Paper only"
    print(f"Running {mode}", flush=True)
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
            local = java_pack("Discovered Java pack")
            put(plugins / source / "java.zip", local)
            upstream = f"http://{LOOPBACK}:{origin.server_port}/upstream.zip"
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
resource-pack-sha1={hashlib.sha1(imported).hexdigest()}
""")
            put(plugins / "PaperMCPackHoster/config.yml",
                f"port: {http_port}\nbind-address: {LOOPBACK}\nrequired: true\n")
        console = root / "console.log"
        thread = threading.Thread(target=origin.serve_forever)
        thread.start()
        try:
            with console.open("wb") as output:
                with subprocess.Popen(
                    [args.java, "-Xms512m", "-Xmx1600m", "-Dterminal.jline=false",
                     "-Dterminal.ansi=false", f"-Djava.io.tmpdir={scratch}", "-jar", args.paper, "--nogui"],
                    cwd=root, stdin=subprocess.PIPE, stdout=output, stderr=subprocess.STDOUT,
                ) as process:
                    try:
                        log = await_server(process, console, bedrock)
                        for line in log.splitlines():
                            if any(marker in line for marker in (
                                "This server is running Paper version", "Loading Geyser version",
                                "Enabling floodgate v",
                            )):
                                print(line, flush=True)
                        check_http(http_port, "Discovered Java pack", f"ServerPackHost:{owner}/java.zip", local)
                        check_http(http_port, "Imported Java pack", f"ServerPackHost:url:{upstream}", imported)
                        if bedrock:
                            print("PASS Geyser registry eligibility, UUID precedence and .key", flush=True)
                            # Paperclip also unpacks Gson and Netty from the Mojang server bundle.
                            client = root / "bedrock-client"
                            client.mkdir()
                            classpath = compile_probe(args, client, "BedrockDownloadProbe",
                                                      sorted((root / "libraries").rglob("*.jar")))
                            probe = subprocess.run(
                                [args.java, "--enable-native-access=ALL-UNNAMED",
                                 f"-Djava.io.tmpdir={scratch}", "-cp", classpath, "BedrockDownloadProbe",
                                 expected_bedrock, str(bedrock_port)],
                                cwd=client, timeout=40,
                            )
                            require(probe.returncode == 0, f"Bedrock download probe failed ({probe.returncode})")
                    finally:
                        stop(process)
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
    common = []
    geyser = []
    for name in ("paper", "plugin", "geyser", "floodgate", "mojang_server"):
        path = getattr(args, name)
        if path and path.is_file():
            setattr(args, name, path.resolve())
        elif name != "mojang_server" or path:
            missing = geyser if name in ("geyser", "floodgate") else common
            missing.append("--" + name.replace("_", "-") + " JAR")
    for name, missing in (("java", common), ("javac", geyser)):
        executable = shutil.which(getattr(args, name))
        if executable:
            setattr(args, name, Path(executable).resolve())
        else:
            missing.append(f"Java 25 {name} executable")
    if not args.accept_eula:
        common.append("--accept-eula")

    ran = False
    for mode in ("paper", "bedrock") if args.mode == "both" else (args.mode,):
        missing = common + (geyser if mode == "bedrock" else [])
        if missing:
            print(f"SKIP {mode}: missing " + ", ".join(missing), flush=True)
            continue
        if not ran:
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
        run(args, mode == "bedrock")
        ran = True
    return 0 if ran else 77


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        sys.exit(f"FAIL {error}")
