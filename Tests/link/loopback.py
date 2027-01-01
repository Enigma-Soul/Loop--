"""只在临时回环端口测试手机、手表和中继，不读取环境中的设备配置。"""

import json
import secrets
import socket
import subprocess
import sys
import threading
import time
from pathlib import Path
from tempfile import TemporaryDirectory

import uvicorn

from libs.loop_remote import create_app


def certificates(root: Path):
    def openssl(*args):
        subprocess.run(
            ["openssl", *args], cwd=root, check=True, capture_output=True, timeout=15
        )

    # 测试 CA 只交给两端的临时客户端，不安装到系统信任库。
    key = ["-newkey", "rsa:2048", "-nodes", "-sha256"]
    openssl(
        "req",
        "-x509",
        *key,
        "-subj",
        "/CN=LoopLinkTest",
        "-days",
        "1",
        "-keyout",
        "ca.key",
        "-out",
        "ca.pem",
        "-addext",
        "basicConstraints=critical,CA:TRUE",
        "-addext",
        "keyUsage=critical,keyCertSign,cRLSign",
    )
    openssl("x509", "-in", "ca.pem", "-outform", "DER", "-out", "ca.der")
    openssl(
        "req",
        "-new",
        *key,
        "-subj",
        "/CN=127.0.0.1",
        "-keyout",
        "server.key",
        "-out",
        "server.csr",
    )
    (root / "extensions").write_text(
        "basicConstraints=critical,CA:FALSE\n"
        "keyUsage=critical,digitalSignature,keyEncipherment\n"
        "extendedKeyUsage=serverAuth\nsubjectAltName=IP:127.0.0.1\n",
        encoding="ascii",
    )
    openssl(
        "x509",
        "-req",
        "-in",
        "server.csr",
        "-CA",
        "ca.pem",
        "-CAkey",
        "ca.key",
        "-CAcreateserial",
        "-days",
        "1",
        "-extfile",
        "extensions",
        "-out",
        "server.pem",
    )


def run(phone: list[str], watch: list[str]):
    with TemporaryDirectory() as folder, socket.socket() as sock:
        root = Path(folder)
        certificates(root)
        token = secrets.token_urlsafe(32)
        (root / "token").write_text(token, encoding="ascii")
        credentials = root / "credentials.json"
        credentials.write_text(
            json.dumps({"test": {"token": token, "roles": ["sim-watch"]}}),
            encoding="ascii",
        )
        sock.bind(("127.0.0.1", 0))
        sock.listen()
        host, port = sock.getsockname()
        server = uvicorn.Server(
            uvicorn.Config(
                create_app("loop", root / "loop.sqlite", credentials),
                host=host,
                port=port,
                proxy_headers=False,
                ssl_certfile=str(root / "server.pem"),
                ssl_keyfile=str(root / "server.key"),
                ws_max_size=4096,
                ws_max_queue=16,
                access_log=False,
                log_level="warning",
            )
        )
        thread = threading.Thread(
            target=server.run, kwargs={"sockets": [sock]}, daemon=True
        )
        thread.start()
        peers = []
        try:
            deadline = time.monotonic() + 10
            while not server.started:
                if not thread.is_alive() or time.monotonic() >= deadline:
                    raise RuntimeError("本机中继启动失败")
                time.sleep(0.05)
            for cmd in (watch, phone):
                peers.append(subprocess.Popen([*cmd, folder, str(port)]))
            deadline = time.monotonic() + 90
            while any(peer.poll() is None for peer in peers):
                if any(peer.returncode for peer in peers) or not thread.is_alive():
                    raise RuntimeError("联调进程异常退出")
                if time.monotonic() >= deadline:
                    raise TimeoutError("联调超时")
                time.sleep(0.1)
            if any(peer.returncode for peer in peers):
                raise RuntimeError("联调未通过")
        finally:
            for peer in peers:
                if peer.poll() is None:
                    peer.kill()
                peer.wait()
            server.should_exit = True
            thread.join(5)


if __name__ == "__main__":
    run([sys.argv[1]], ["java", "-cp", sys.argv[2], "org.loopremote.watch.WatchPeerKt"])
