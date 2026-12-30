import asyncio
from dataclasses import dataclass, field
from time import monotonic
from typing import Literal

from anyio import CancelScope
from fastapi import FastAPI, HTTPException, WebSocket, WebSocketDisconnect
from fastapi.security import HTTPAuthorizationCredentials

# 单进程中每个凭据最多一对连接。中继不解密、不落盘，也不跨会话排队。
MAX_FRAME = 2048
MAX_WAIT = 0.75
PULSE = 10.0


@dataclass(eq=False)
class Peer:
    outbox: asyncio.Queue = field(default_factory=lambda: asyncio.Queue(8))
    other: "Peer | None" = None
    hello: bool = False
    ended: bool = False

    def stop(self):
        self.ended = True
        while not self.outbox.empty():
            self.outbox.get_nowait()
        self.outbox.put_nowait(None)

    def forward(self, data: bytes):
        peer = self.other
        if self.ended or peer is None or peer.ended:
            raise ValueError
        if not self.hello:
            # 版本、随机挑战、未压缩的 P-256 公钥。
            if len(data) != 82 or data[0] != 1 or data[17] != 4:
                raise ValueError
            self.hello = True
        elif not peer.hello or not 30 <= len(data) <= MAX_FRAME or data[0] != 2:
            raise ValueError
        peer.outbox.put_nowait((monotonic(), data))


def configure_paired_link(app: FastAPI, auth):
    peers: dict[tuple[str, str], Peer] = {}
    verify = auth("sim-watch")

    @app.websocket("/v1/sim/ws/bridge/{side}")
    async def bridge(ws: WebSocket, side: Literal["phone", "watch"]):
        scheme, _, token = ws.headers.get("authorization", "").partition(" ")
        if ws.url.scheme != "wss" or scheme.lower() != "bearer" or not token:
            await ws.close()
            return
        credentials = HTTPAuthorizationCredentials(scheme=scheme, credentials=token)
        try:
            device = verify(credentials)
        except HTTPException:
            await ws.close()
            return

        key = (device, side)
        opposite = (device, "watch" if side == "phone" else "phone")
        peer = Peer()
        await ws.accept()
        if key in peers or (opposite in peers and peers[opposite].other is not None):
            await ws.close(code=1013)
            return
        peers[key] = peer
        peer.other = peers.get(opposite)
        if peer.other is not None:
            peer.other.other = peer
            peer.other.outbox.put_nowait((monotonic(), "joined"))
        incoming = outgoing = None
        close_code = 1000
        try:
            await asyncio.wait_for(
                ws.send_text("joined" if peer.other else "waiting"), MAX_WAIT
            )
            last_receive = last_send = monotonic()
            incoming = asyncio.create_task(ws.receive())
            outgoing = asyncio.create_task(peer.outbox.get())
            while not peer.ended:
                done, _ = await asyncio.wait(
                    (incoming, outgoing),
                    timeout=PULSE,
                    return_when=asyncio.FIRST_COMPLETED,
                )
                if peer.ended or verify(credentials) != device:
                    break
                if monotonic() - last_receive > 3 * PULSE:
                    raise TimeoutError
                # 如果断线和待发送数据同时到达，优先终止会话。
                if incoming in done:
                    event = incoming.result()
                    if event["type"] == "websocket.disconnect":
                        return
                    if event.get("bytes") is not None:
                        peer.forward(event["bytes"])
                    elif event.get("text") != "pulse":
                        raise ValueError
                    last_receive = monotonic()
                    incoming = asyncio.create_task(ws.receive())
                if outgoing in done:
                    item = outgoing.result()
                    if item is None:
                        break
                    created, data = item
                    if monotonic() - created > MAX_WAIT:
                        raise TimeoutError
                    send = ws.send_bytes if isinstance(data, bytes) else ws.send_text
                    await asyncio.wait_for(send(data), MAX_WAIT)
                    last_send = monotonic()
                    outgoing = asyncio.create_task(peer.outbox.get())
                elif monotonic() - last_send >= PULSE:
                    await asyncio.wait_for(ws.send_text("pulse"), MAX_WAIT)
                    last_send = monotonic()
        except (WebSocketDisconnect, OSError, asyncio.QueueFull):
            close_code = 1011
        except (ValueError, HTTPException):
            close_code = 1008
        finally:
            peers.pop(key, None)
            peer.stop()
            if peer.other is not None:
                peer.other.stop()
            tasks = [task for task in (incoming, outgoing) if task is not None]
            for task in tasks:
                task.cancel()
            with CancelScope(shield=True):
                await asyncio.gather(*tasks, return_exceptions=True)
        await ws.close(code=close_code)
