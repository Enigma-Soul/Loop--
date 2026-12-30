import asyncio
import hmac
import json
import logging
import sqlite3
from contextlib import asynccontextmanager, contextmanager
from datetime import UTC, datetime, timedelta
from pathlib import Path
from time import monotonic
from typing import Annotated, Literal

from anyio import CancelScope
from fastapi import (
    Depends,
    FastAPI,
    HTTPException,
    Request,
    WebSocket,
    WebSocketDisconnect,
)
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from pydantic import AwareDatetime, BaseModel, ConfigDict, Field
from starlette.concurrency import run_in_threadpool
from starlette.responses import JSONResponse

from libs.nightscout import Nightscout, NightscoutError
from libs.paired_link import configure_paired_link

Identifier = Annotated[str, Field(pattern=r"^[A-Za-z0-9_.:-]{1,128}$")]
bearer = HTTPBearer(auto_error=False)
logger = logging.getLogger(__name__)


class Probe(BaseModel):
    model_config = ConfigDict(extra="forbid")

    probe_id: Identifier
    watch_id: Identifier
    ttl_seconds: Annotated[int, Field(ge=5, le=300)] = 60


class ImportReading(BaseModel):
    model_config = ConfigDict(extra="forbid")

    event_id: Identifier
    source: Identifier
    measured_at: AwareDatetime
    value: Annotated[float, Field(gt=0, le=1000)]
    unit: Literal["mg/dL", "mmol/L"]
    direction: (
        Literal[
            "DoubleUp",
            "SingleUp",
            "FortyFiveUp",
            "Flat",
            "FortyFiveDown",
            "SingleDown",
            "DoubleDown",
            "NONE",
            "NOT COMPUTABLE",
            "RATE OUT OF RANGE",
        ]
        | None
    ) = None


@contextmanager
def database(path: Path):
    connection = sqlite3.connect(path, timeout=20)
    connection.row_factory = sqlite3.Row
    try:
        with connection:
            yield connection
    finally:
        connection.close()


def create_app(service: str, db: Path, credentials: Path) -> FastAPI:
    auth = authorization(credentials)
    nightscout = Nightscout.from_environment() if service == "bridge" else None

    app = FastAPI(
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
        lifespan=bridge_lifespan(db, nightscout) if nightscout else None,
    )

    @app.middleware("http")
    async def enforce_https(request: Request, call_next):
        if request.url.scheme != "https":
            return JSONResponse({"detail": "HTTPS required"}, status_code=400)
        response = await call_next(request)
        response.headers["Cache-Control"] = "no-store"
        return response

    if service == "loop":
        configure_loop(app, db, auth)
        configure_paired_link(app, auth)
    elif nightscout is not None:
        configure_bridge(app, db, auth, nightscout)
    else:
        raise ValueError("Unknown service")
    return app


def authorization(path: Path):
    def for_role(role):
        def authorize(
            credential: Annotated[HTTPAuthorizationCredentials | None, Depends(bearer)],
        ) -> str:
            if credential is None:
                raise HTTPException(401, "Bearer token required")
            try:
                devices = json.loads(path.read_text(encoding="utf-8"))
                for device, config in devices.items():
                    token = config["token"]
                    if hmac.compare_digest(
                        credential.credentials.encode(), token.encode()
                    ):
                        if len(token) >= 32 and role in config["roles"]:
                            return device
                        raise HTTPException(403, "Role required")
            except (OSError, ValueError, TypeError, AttributeError, KeyError):
                raise HTTPException(503, "Credentials unavailable") from None
            raise HTTPException(401, "Invalid token")

        return authorize

    return for_role


def check_time(measured_at):
    if measured_at > datetime.now(UTC) + timedelta(minutes=2):
        raise HTTPException(422, "Reading timestamp is in the future")


def probe_status(row):
    status = dict(row)
    if row["received"] is not None:
        state = "confirmed"
    elif row["expires"] <= datetime.now(UTC).timestamp():
        state = "unknown" if row["delivered"] is not None else "expired"
    else:
        state = "delivered" if row["delivered"] is not None else "pending"
    return {**status, "state": state}


def configure_loop(app, db, auth):
    with database(db) as con:
        con.execute("BEGIN IMMEDIATE")
        con.execute("""
            CREATE TABLE IF NOT EXISTS probes (
                probe_id TEXT PRIMARY KEY, watch_id TEXT, expires REAL, received REAL,
                accepted REAL NOT NULL, delivered REAL
            )
        """)
        columns = {row["name"] for row in con.execute("PRAGMA table_info(probes)")}
        if "accepted" not in columns:
            con.execute("ALTER TABLE probes ADD COLUMN accepted REAL")
            # 旧表未保存受理时间，使用当时可知的最早时间上界。
            now = datetime.now(UTC).timestamp()
            con.execute(
                "UPDATE probes SET accepted=MIN(expires, COALESCE(received, ?), ?)",
                (now, now),
            )
        if "delivered" not in columns:
            con.execute("ALTER TABLE probes ADD COLUMN delivered REAL")

    # 单进程内保存短时连接状态，服务重启后等待手表重新上报。
    links: dict[str, tuple[str, float]] = {}
    listeners: dict[tuple[str, str], set[asyncio.Event]] = {}

    def notify(role, watch):
        for event in listeners.get((role, watch), ()):
            event.set()

    @app.post("/v1/sim/link/{state}")
    async def report_link(
        state: Literal["connected", "disconnected"],
        device: str = Depends(auth("sim-watch")),
    ):
        links[device] = (state, monotonic())
        notify("control", device)
        return {"state": state}

    @app.get("/v1/sim/link/{watch_id}")
    async def read_link(watch_id: Identifier, _: str = Depends(auth("sim-control"))):
        report = links.get(watch_id)
        if report is None or monotonic() - report[1] >= 45:
            return {"state": "unknown"}
        return {"state": report[0], "age": int(monotonic() - report[1])}

    @app.post("/v1/sim/probes")
    async def create_probe(probe: Probe, device: str = Depends(auth("sim-control"))):
        result = await run_in_threadpool(insert_probe, probe)
        notify("watch", probe.watch_id)
        return result

    def insert_probe(probe):
        with database(db) as con:
            con.execute("BEGIN IMMEDIATE")
            now = datetime.now(UTC).timestamp()
            con.execute(
                "INSERT OR IGNORE INTO probes (probe_id, watch_id, expires, accepted) "
                "VALUES (?, ?, ?, ?)",
                (probe.probe_id, probe.watch_id, now + probe.ttl_seconds, now),
            )
            row = con.execute(
                "SELECT * FROM probes WHERE probe_id=?", (probe.probe_id,)
            ).fetchone()
            if row["watch_id"] != probe.watch_id:
                raise HTTPException(409, "Probe already belongs to another watch")
        return probe_status(row)

    @app.get("/v1/sim/probes")
    def pending(device: str = Depends(auth("sim-watch"))):
        with database(db) as con:
            rows = con.execute(
                "SELECT probe_id, expires FROM probes "
                "WHERE watch_id=? AND received IS NULL AND delivered IS NULL AND expires>? "
                "ORDER BY expires, probe_id LIMIT 20",
                (device, datetime.now(UTC).timestamp()),
            ).fetchall()
        return [dict(row) for row in rows]

    @app.get("/v1/sim/probes/{probe_id}")
    def status(probe_id: str, device: str = Depends(auth("sim-control"))):
        with database(db) as con:
            row = con.execute(
                "SELECT * FROM probes WHERE probe_id=?", (probe_id,)
            ).fetchone()
        if row is None:
            raise HTTPException(404, "Probe not found")
        return probe_status(row)

    @app.post("/v1/sim/probes/{probe_id}/delivery")
    def delivery(probe_id: str, device: str = Depends(auth("sim-watch"))):
        with database(db) as con:
            con.execute("BEGIN IMMEDIATE")
            row = con.execute(
                "SELECT expires, received, delivered FROM probes "
                "WHERE probe_id=? AND watch_id=?",
                (probe_id, device),
            ).fetchone()
            if row is None:
                raise HTTPException(404, "Probe not found")
            if row["delivered"] is not None:
                return {"delivered": row["delivered"], "first_delivery": False}
            if row["received"] is not None:
                raise HTTPException(409, "Probe already confirmed")
            now = datetime.now(UTC).timestamp()
            if row["expires"] <= now:
                raise HTTPException(410, "Probe expired")
            con.execute(
                "UPDATE probes SET delivered=? WHERE probe_id=?", (now, probe_id)
            )
        return {"delivered": now, "first_delivery": True}

    @app.post("/v1/sim/probes/{probe_id}/receipt")
    def receipt(probe_id: str, device: str = Depends(auth("sim-watch"))):
        with database(db) as con:
            con.execute("BEGIN IMMEDIATE")
            now = datetime.now(UTC).timestamp()
            row = con.execute(
                "SELECT expires, received FROM probes WHERE probe_id=? AND watch_id=?",
                (probe_id, device),
            ).fetchone()
            if row is None:
                raise HTTPException(404, "Probe not found")
            if row["received"] is not None:
                return {"received": row["received"]}
            if row["expires"] <= now:
                raise HTTPException(410, "Probe expired")
            con.execute(
                "UPDATE probes SET received=? WHERE probe_id=?", (now, probe_id)
            )
        return {"received": now}

    def next_probe(watch):
        # 未确认的模拟探针在重连时重发，沿用数据库中的幂等送达和回执。
        with database(db) as con:
            row = con.execute(
                "SELECT probe_id FROM probes WHERE watch_id=? AND received IS NULL "
                "AND expires>? ORDER BY expires, probe_id LIMIT 1",
                (watch, datetime.now(UTC).timestamp()),
            ).fetchone()
        return row["probe_id"] if row else None

    @app.websocket("/v1/sim/ws/watch")
    async def watch_socket(ws: WebSocket):
        await stream(ws, "watch", None)

    @app.websocket("/v1/sim/ws/control/{watch_id}")
    async def control_socket(ws: WebSocket, watch_id: Identifier):
        await stream(ws, "control", watch_id)

    @app.websocket("/v1/sim/ws/paired")
    async def paired_socket(ws: WebSocket):
        await stream(ws, "control", None)

    async def handle_watch(ws, device, frame, event):
        if frame.get("type") == "link" and frame.get("state") in (
            "connected",
            "disconnected",
        ):
            await report_link(frame["state"], device)
        elif frame.get("type") == "receipt" and isinstance(frame.get("probe_id"), str):
            probe_id = frame["probe_id"]
            try:
                await run_in_threadpool(delivery, probe_id, device)
                await run_in_threadpool(receipt, probe_id, device)
                await ws.send_json({"type": "confirmed", "probe_id": probe_id})
            except HTTPException as exc:
                await ws.send_json({"type": "error", "code": exc.status_code})
            event.set()
        else:
            raise ValueError

    async def handle_control(ws, device, watch, frame):
        if frame.get("type") == "status" and isinstance(frame.get("probe_id"), str):
            result = await run_in_threadpool(status, frame["probe_id"], device)
            if result["watch_id"] != watch:
                raise ValueError
        elif frame.get("type") == "probe":
            probe = Probe.model_validate({**frame["probe"], "watch_id": watch})
            result = await create_probe(probe, device)
        else:
            raise ValueError
        await ws.send_json({"type": "probe", **result})

    async def stream(ws, role, watch):
        scheme, _, token = ws.headers.get("authorization", "").partition(" ")
        if ws.url.scheme != "wss" or scheme.lower() != "bearer" or not token:
            await ws.close()
            return
        # 共用令牌只能订阅令牌所属手表，不能指定其他设备或发送控制消息。
        paired = role == "control" and watch is None
        verify = auth("sim-watch" if paired else "sim-" + role)
        credential = HTTPAuthorizationCredentials(scheme=scheme, credentials=token)
        try:
            device = verify(credential)
        except HTTPException:
            await ws.close()
            return
        watch = watch or device
        await ws.accept()
        event = asyncio.Event()
        event.set()
        subscribers = listeners.setdefault((role, watch), set())
        subscribers.add(event)
        incoming = asyncio.create_task(ws.receive_json())
        wake = None
        try:
            while True:
                if verify(credential) != device:
                    raise ValueError
                if role == "control":
                    event.clear()
                    await ws.send_json(
                        {"type": "link", **await read_link(watch, device)}
                    )
                elif event.is_set():
                    event.clear()
                    probe_id = await run_in_threadpool(next_probe, device)
                    if probe_id:
                        await ws.send_json({"type": "probe", "probe_id": probe_id})
                wake = asyncio.create_task(event.wait())
                done, _ = await asyncio.wait(
                    {incoming, wake}, timeout=15, return_when=asyncio.FIRST_COMPLETED
                )
                wake.cancel()
                if incoming not in done:
                    continue
                frame = incoming.result()
                if not isinstance(frame, dict) or verify(credential) != device:
                    raise ValueError
                if paired:
                    raise ValueError
                if role == "watch":
                    await handle_watch(ws, device, frame, event)
                else:
                    await handle_control(ws, device, watch, frame)
                incoming = asyncio.create_task(ws.receive_json())
        except (WebSocketDisconnect, OSError):
            pass
        except (ValueError, TypeError, KeyError, HTTPException):
            await ws.close(code=1008)
        finally:
            subscribers.discard(event)
            if not subscribers:
                listeners.pop((role, watch), None)
                if role == "watch":
                    links.pop(watch, None)
                    notify("control", watch)
            tasks = [task for task in (incoming, wake) if task is not None]
            for task in tasks:
                task.cancel()
            # 客户端退出时，先回收已取消的接收和唤醒任务。
            with CancelScope(shield=True):
                await asyncio.gather(*tasks, return_exceptions=True)


def configure_bridge(app, db, auth, nightscout):
    with database(db) as con:
        con.execute("""
            CREATE TABLE IF NOT EXISTS outbox (
                device TEXT, event_id TEXT, payload TEXT, sent INTEGER DEFAULT 0,
                PRIMARY KEY (device, event_id)
            )
        """)

    @app.post("/v1/import", status_code=202)
    def import_reading(reading: ImportReading, device: str = Depends(auth("import"))):
        check_time(reading.measured_at)
        entry = nightscout.entry(device, reading)
        if not 0 < entry["sgv"] <= 1000:
            raise HTTPException(422, "Glucose outside supported range after conversion")
        payload = json.dumps(entry, sort_keys=True)
        with database(db) as con:
            con.execute(
                "INSERT OR IGNORE INTO outbox (device, event_id, payload) VALUES (?, ?, ?)",
                (device, reading.event_id, payload),
            )
            row = con.execute(
                "SELECT payload, sent FROM outbox WHERE device=? AND event_id=?",
                (device, reading.event_id),
            ).fetchone()
            if row["payload"] != payload:
                raise HTTPException(409, "Event already has a different payload")
        return {"state": "sent" if row["sent"] else "queued"}

    @app.post("/v1/flush")
    def flush(device: str = Depends(auth("flush"))):
        try:
            return {"sent": flush_outbox(db, nightscout)}
        except NightscoutError:
            raise HTTPException(502, "Nightscout delivery failed") from None


def flush_outbox(db, nightscout):
    sent = 0
    # SQLite 写锁串行化查重与写入。发送失败时，队列记录留待重试。
    for _ in range(20):
        with database(db) as con:
            con.execute("BEGIN IMMEDIATE")
            row = con.execute(
                "SELECT rowid, payload FROM outbox WHERE sent=0 ORDER BY rowid LIMIT 1"
            ).fetchone()
            if row is None:
                break
            nightscout.send(json.loads(row["payload"]))
            con.execute("UPDATE outbox SET sent=1 WHERE rowid=?", (row["rowid"],))
            sent += 1
    return sent


def bridge_lifespan(db, nightscout):
    async def worker(stop):
        while not stop.is_set():
            try:
                await run_in_threadpool(flush_outbox, db, nightscout)
            except (NightscoutError, sqlite3.OperationalError):
                logger.warning("Pending Nightscout delivery will be retried")
            try:
                await asyncio.wait_for(stop.wait(), timeout=15)
            except TimeoutError:
                pass

    @asynccontextmanager
    async def lifespan(app):
        stop = asyncio.Event()
        task = asyncio.create_task(worker(stop))
        try:
            yield
        finally:
            stop.set()
            await task

    return lifespan
