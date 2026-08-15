#!/usr/bin/env python3
import asyncio
import base64
import hashlib
import json
import logging
import math
import os
import re
import secrets
import socket
import threading
import time
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse
from urllib.parse import unquote

TCP_HOST = os.getenv("VEHICLE_TCP_HOST", "0.0.0.0")
TCP_PORT = int(os.getenv("VEHICLE_TCP_PORT", "5011"))
HTTP_HOST = os.getenv("VEHICLE_HTTP_HOST", "127.0.0.1")
HTTP_PORT = int(os.getenv("VEHICLE_HTTP_PORT", "5012"))
DEVICE_ID = os.getenv("VEHICLE_DEVICE_ID", "niu-g0")
API_TOKEN = os.environ["VEHICLE_API_TOKEN"]
APP_API_TOKEN = os.getenv("VEHICLE_APP_API_TOKEN", API_TOKEN)
TCP_DEVICE_TOKEN = os.getenv("VEHICLE_TCP_DEVICE_TOKEN", "")
OTA_FILE = os.getenv("VEHICLE_OTA_FILE", "")
OTA_VERSION = os.getenv("VEHICLE_OTA_VERSION", "")
OTA_DOWNLOAD_URL = os.getenv("VEHICLE_OTA_DOWNLOAD_URL", "")
OTA_RELEASE_NOTES = os.getenv("VEHICLE_OTA_RELEASE_NOTES", "")
FIRMWARE_DIR = Path(os.getenv("VEHICLE_FIRMWARE_DIR", "/var/lib/vehicle-gateway/firmware"))
FIRMWARE_CATALOG_FILE = Path(os.getenv("VEHICLE_FIRMWARE_CATALOG", "/var/lib/vehicle-gateway/firmware/catalog.json"))
ADMIN_USERNAME = os.getenv("VEHICLE_ADMIN_USERNAME", "admin")
ADMIN_PASSWORD = os.getenv("VEHICLE_ADMIN_PASSWORD", "")
ADMIN_USERS_FILE = Path(os.getenv("VEHICLE_ADMIN_USERS", "/var/lib/vehicle-gateway/admin_users.json"))
ADMIN_AUDIT_FILE = Path(os.getenv("VEHICLE_ADMIN_AUDIT", "/var/log/vehicle-gateway/admin-audit.log"))
# 管理后台会话采用短周期滑动过期。记住用户名不等于长期保留管理权限。
ADMIN_SESSION_TTL_SECONDS = int(os.getenv("VEHICLE_ADMIN_SESSION_TTL", str(8 * 60 * 60)))
# 管理后台与 API 同源部署；不再允许其它子域携带管理员 Cookie 跨域调用。
ADMIN_ORIGIN = os.getenv("VEHICLE_ADMIN_ORIGIN", "http://localhost:5012").rstrip("/")
ADMIN_CORS_ORIGINS = {ADMIN_ORIGIN}
# 与 ESP32 AppConfig::OtaMaxImageBytes 保持一致，避免后台发布设备无法写入的镜像。
MAX_FIRMWARE_BYTES = 0x180000
STATE_FILE = Path(os.getenv("VEHICLE_STATE_FILE", "/var/lib/vehicle-gateway/state.json"))
LOG_FILE = os.getenv("VEHICLE_LOG_FILE", "/var/log/vehicle-gateway/gateway.log")
RAW_DATA_FILE = Path(os.getenv("VEHICLE_RAW_DATA_FILE", "/var/lib/vehicle-gateway/raw_data.jsonl"))
RAW_DATA_LIMIT = 2000
RAW_DATA_MAX_BYTES = int(os.getenv("VEHICLE_RAW_DATA_MAX_BYTES", str(5 * 1024 * 1024)))
DEVICE_ONLINE_TIMEOUT_SECONDS = int(os.getenv("VEHICLE_ONLINE_TIMEOUT", "150"))

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s %(levelname)s %(message)s",
    handlers=[logging.FileHandler(LOG_FILE), logging.StreamHandler()],
)
log = logging.getLogger("vehicle-gateway")

connections = {}
state_lock = threading.Lock()
state = {"devices": {}}
tcp_loop = None
ota_locks = {}
ota_inbox = {}
ota_status = {}
admin_sessions = {}
admin_session_lock = threading.Lock()
login_failures = {}
login_failure_lock = threading.Lock()
command_attempts = {}
command_attempt_lock = threading.Lock()


def append_raw_frame(device_id, direction, transport, payload, recognized_type=None):
    """Persist a bounded audit trail of module traffic for the web console."""
    frame = {
        "id": secrets.token_hex(8), "received_at": now_iso(), "device_id": device_id,
        "direction": direction, "transport": transport, "payload": payload,
        "recognized_type": recognized_type or recognize_raw_type(payload),
    }
    try:
        RAW_DATA_FILE.parent.mkdir(parents=True, exist_ok=True)
        with RAW_DATA_FILE.open("a", encoding="utf-8") as stream:
            stream.write(json.dumps(frame, ensure_ascii=False) + "\n")
        # 保留最近的审计记录，避免公网噪声或设备异常导致磁盘无限增长。
        if RAW_DATA_FILE.stat().st_size > RAW_DATA_MAX_BYTES:
            lines = RAW_DATA_FILE.read_text(encoding="utf-8").splitlines()[-RAW_DATA_LIMIT:]
            temporary = RAW_DATA_FILE.with_suffix(".rotate")
            temporary.write_text("\n".join(lines) + ("\n" if lines else ""), encoding="utf-8")
            temporary.replace(RAW_DATA_FILE)
    except OSError:
        log.exception("cannot persist raw module frame")
    return frame


def recognize_raw_type(payload):
    token = re.split(r"[\\s,]+", str(payload).strip(), maxsplit=1)[0].upper() if str(payload).strip() else ""
    aliases = {
        "STATE": "STATE", "STATUS": "STATE", "LOCK": "LOCK", "UNLOCK": "UNLOCK",
        "REMOTE_LOCK": "REMOTE_LOCK", "REMOTE_UNLOCK": "REMOTE_UNLOCK",
        "FIND_VEHICLE": "FIND_VEHICLE", "ALARM_ON": "ALARM_ON", "ALARM_OFF": "ALARM_OFF",
        "OTA_BEGIN": "OTA_BEGIN", "OTA_CHUNK": "OTA_CHUNK", "OTA_CANCEL": "OTA_CANCEL",
        "OTA_READY": "OTA_READY", "OTA_ACK": "OTA_ACK", "OTA_OK": "OTA_OK",
    }
    return aliases.get(token, "UNRECOGNIZED")


def load_raw_frames(device_id=None, limit=200):
    try:
        lines = RAW_DATA_FILE.read_text(encoding="utf-8").splitlines()[-RAW_DATA_LIMIT:]
    except (FileNotFoundError, OSError):
        return []
    frames = []
    for line in reversed(lines):
        try:
            item = json.loads(line)
        except json.JSONDecodeError:
            continue
        if item.get("recognized_type") in (None, "", "UNRECOGNIZED"):
            item["recognized_type"] = recognize_raw_type(item.get("payload", ""))
        if device_id and item.get("device_id") != device_id:
            continue
        frames.append(item)
        if len(frames) >= limit:
            break
    return frames


def latest_device_id():
    """选择最近一次有硬件状态上报的在线连接，避免按字典插入顺序误选旧会话。"""
    devices = state.get("devices", {})
    if not devices:
        return None
    candidates = [
        (device_id, item)
        for device_id, item in devices.items()
        if item.get("hardware_status")
    ] or list(devices.items())
    online = [(device_id, item) for device_id, item in candidates if device_is_online(device_id, item)]
    pool = online or candidates
    return max(pool, key=lambda pair: pair[1].get("last_seen") or "")[0]


def load_firmware_catalog():
    try:
        return json.loads(FIRMWARE_CATALOG_FILE.read_text(encoding="utf-8"))
    except (FileNotFoundError, json.JSONDecodeError):
        return {"releases": []}


def save_firmware_catalog(catalog):
    FIRMWARE_CATALOG_FILE.parent.mkdir(parents=True, exist_ok=True)
    temporary = FIRMWARE_CATALOG_FILE.with_suffix(".tmp")
    temporary.write_text(json.dumps(catalog, ensure_ascii=False, indent=2), encoding="utf-8")
    temporary.replace(FIRMWARE_CATALOG_FILE)


def password_hash(password, salt=None):
    salt = salt or secrets.token_bytes(16)
    digest = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, 210_000)
    return {"iterations": 210_000, "salt": base64.b64encode(salt).decode("ascii"), "digest": base64.b64encode(digest).decode("ascii")}


def password_matches(password, record):
    try:
        salt = base64.b64decode(record["salt"])
        digest = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, int(record["iterations"]))
        return secrets.compare_digest(base64.b64encode(digest).decode("ascii"), record["digest"])
    except (KeyError, ValueError, TypeError):
        return False


# 不存在的用户名也执行同等成本的 PBKDF2，避免通过响应时间枚举管理员账号。
DUMMY_ADMIN_PASSWORD_RECORD = password_hash(secrets.token_urlsafe(24))


def load_admin_users():
    try:
        data = json.loads(ADMIN_USERS_FILE.read_text(encoding="utf-8"))
        if isinstance(data, dict) and isinstance(data.get("users"), list) and data["users"]:
            return data
    except (FileNotFoundError, json.JSONDecodeError, OSError):
        pass
    if not ADMIN_PASSWORD:
        raise RuntimeError("VEHICLE_ADMIN_PASSWORD is required when no admin user database exists")
    record = {"username": ADMIN_USERNAME, "password": password_hash(ADMIN_PASSWORD)}
    data = {"users": [record]}
    try:
        save_admin_users(data)
    except OSError as exc:
        log.warning("cannot persist admin user file: %s", exc)
    return data


def save_admin_users(users):
    ADMIN_USERS_FILE.parent.mkdir(parents=True, exist_ok=True)
    temporary = ADMIN_USERS_FILE.with_suffix(".tmp")
    temporary.write_text(json.dumps(users, ensure_ascii=False, indent=2), encoding="utf-8")
    temporary.replace(ADMIN_USERS_FILE)


def audit_admin(action, username, detail=""):
    ADMIN_AUDIT_FILE.parent.mkdir(parents=True, exist_ok=True)
    with ADMIN_AUDIT_FILE.open("a", encoding="utf-8") as stream:
        stream.write(json.dumps({"time": now_iso(), "username": username, "action": action, "detail": detail}, ensure_ascii=False) + "\n")


def admin_session_info(headers):
    cookies = {}
    for item in headers.get("Cookie", "").split(";"):
        if "=" in item:
            key, value = item.strip().split("=", 1)
            cookies[key] = value
    session_id = cookies.get("admin_session", "")
    with admin_session_lock:
        session = admin_sessions.get(session_id)
        if not session or session["expires"] < time.time():
            admin_sessions.pop(session_id, None)
            return None
        session["expires"] = time.time() + ADMIN_SESSION_TTL_SECONDS
        return dict(session)


def admin_session_user(headers):
    session = admin_session_info(headers)
    return session["username"] if session else None


def admin_mutation_user(headers):
    """Require a valid admin session, same-origin browser request and CSRF token."""
    session = admin_session_info(headers)
    if not session:
        return None
    origin = headers.get("Origin", "").rstrip("/")
    referer = headers.get("Referer", "")
    if origin and origin != ADMIN_ORIGIN:
        return None
    if not origin and referer and not referer.startswith(ADMIN_ORIGIN + "/"):
        return None
    supplied = headers.get("X-CSRF-Token", "")
    if not supplied or not secrets.compare_digest(supplied, session.get("csrf_token", "")):
        return None
    return session["username"]


def admin_cookie_value(session_id, max_age=ADMIN_SESSION_TTL_SECONDS):
    return f"admin_session={session_id}; HttpOnly; Secure; SameSite=Lax; Path=/; Max-Age={max_age}"


def device_is_online(device_id, item=None):
    """Derive online state from the live TCP writer and a recent heartbeat/data timestamp."""
    item = item or state.get("devices", {}).get(device_id, {})
    writer = connections.get(device_id)
    if writer is None or writer.is_closing():
        return False
    try:
        last_seen = datetime.fromisoformat(str(item.get("last_seen", "")))
        if last_seen.tzinfo is None:
            last_seen = last_seen.replace(tzinfo=timezone.utc)
        age = (datetime.now(timezone.utc) - last_seen.astimezone(timezone.utc)).total_seconds()
        return 0 <= age <= DEVICE_ONLINE_TIMEOUT_SECONDS
    except (TypeError, ValueError):
        return False


def public_state_snapshot():
    """Return an API-safe copy with online flags derived from current connections."""
    payload = json.loads(json.dumps(state))
    for device_id, item in payload.get("devices", {}).items():
        item["connected"] = device_is_online(device_id, item)
    return payload


def firmware_path(version):
    # 版本号只允许安全字符，避免通过接口访问服务器任意路径。
    if not re.fullmatch(r"[A-Za-z0-9._-]{1,64}", version):
        raise ValueError("invalid version")
    return FIRMWARE_DIR / f"{version}.bin"


FIXED_LOCATION_PATTERN = re.compile(
    r"(?<![\d.])([+-]?\d{1,3}\.\d{4,})(?:_|,|\s+)([+-]?\d{1,2}\.\d{4,})(?![\d.])"
)
GPS_LOCATION_PATTERN = re.compile(
    # 同时兼容 gps 和 gpsext：后者在方位前多一个 0/1 定位标志。
    r"config,gps,ok,(?:([01]),)?([EW]),([+-]?\d{1,3}\.\d+),([NS]),([+-]?\d{1,2}\.\d+)",
    re.I,
)
STATUS_PATTERN = re.compile(r"(?:^|\r?\n)STATUS,([^\r\n]+)")


def parse_locations(text):
    """Extract valid WGS84 longitude/latitude pairs from DTU payloads."""
    result = []
    for match in GPS_LOCATION_PATTERN.finditer(text):
        fix, longitude_type, longitude_text, latitude_type, latitude_text = match.groups()
        if fix == "0":
            continue
        longitude = abs(float(longitude_text)) * (-1 if longitude_type.upper() == "W" else 1)
        latitude = abs(float(latitude_text)) * (-1 if latitude_type.upper() == "S" else 1)
        if -180 <= longitude <= 180 and -90 <= latitude <= 90:
            point = (longitude, latitude)
            if point not in result and not (abs(longitude) < 0.000001 and abs(latitude) < 0.000001):
                result.append(point)
    for match in FIXED_LOCATION_PATTERN.finditer(text):
        longitude, latitude = float(match.group(1)), float(match.group(2))
        if -180 <= longitude <= 180 and -90 <= latitude <= 90:
            point = (longitude, latitude)
            if point not in result and not (abs(longitude) < 0.000001 and abs(latitude) < 0.000001):
                result.append(point)
    return result


def parse_hardware_status(text):
    match = STATUS_PATTERN.search(text)
    if not match:
        return None
    values = {}
    for item in match.group(1).split(","):
        if "=" not in item:
            continue
        key, value = item.split("=", 1)
        values[key.strip()] = int(value) if value.strip().isdigit() else value.strip()
    values["updated_at"] = now_iso()
    return values


def haversine_m(lon1, lat1, lon2, lat2):
    radius = 6371008.8
    phi1, phi2 = math.radians(lat1), math.radians(lat2)
    dphi = math.radians(lat2 - lat1)
    dlambda = math.radians(lon2 - lon1)
    a = math.sin(dphi / 2) ** 2 + math.cos(phi1) * math.cos(phi2) * math.sin(dlambda / 2) ** 2
    return 2 * radius * math.asin(min(1, math.sqrt(a)))


def record_location(device_id, lon, lat):
    timestamp = now_iso()
    with state_lock:
        item = state["devices"].setdefault(device_id, {})
        hardware_status = item.get("hardware_status") or {}
        running = (
            hardware_status.get("power") == 1
            or hardware_status.get("mode") in {"BLE_OWNER", "REMOTE_BORROW"}
        )
        previous = item.get("mileage_anchor") or {}
        distance = 0.0
        if running and previous.get("running") is True and previous.get("longitude") is not None and previous.get("latitude") is not None:
            distance = haversine_m(float(previous["longitude"]), float(previous["latitude"]), lon, lat)
            try:
                elapsed = max(0.0, (datetime.fromisoformat(timestamp) - datetime.fromisoformat(previous["timestamp"])).total_seconds())
            except (KeyError, TypeError, ValueError):
                elapsed = 0.0
            # 过滤静止 GPS 漂移、不可能跳点和超出电动车范围的速度。
            if distance < 5.0 or distance > 5000 or (elapsed > 0 and distance / elapsed > 50.0):
                distance = 0.0
        point = {"longitude": lon, "latitude": lat, "timestamp": timestamp}
        item["location"] = point
        item["total_mileage_m"] = float(item.get("total_mileage_m", 0.0)) + distance
        # 锁车期间也更新锚点，但标记为非行驶；下次解锁后不会把搬运距离计入里程。
        item["mileage_anchor"] = {**point, "running": running}
        track = item.setdefault("track", [])
        track.append(point)
        del track[:-2000]
        save_state()
    log.info("location device=%s lon=%.7f lat=%.7f +%.1fm", device_id, lon, lat, distance)


def now_iso():
    return datetime.now(timezone.utc).isoformat()


def save_state():
    STATE_FILE.parent.mkdir(parents=True, exist_ok=True)
    tmp = STATE_FILE.with_suffix(".tmp")
    tmp.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")
    tmp.replace(STATE_FILE)


def load_state():
    global state
    try:
        state = json.loads(STATE_FILE.read_text(encoding="utf-8"))
    except (FileNotFoundError, json.JSONDecodeError):
        state = {"devices": {}}


def authorized(headers):
    value = headers.get("Authorization", "")
    # 管理后台登录后使用 HttpOnly 会话 Cookie；允许该会话读取后台所需的
    # 设备、地图、轨迹和硬件状态接口，同时仍保留 App 使用 Bearer Token 的方式。
    # 管理会话只在服务端内存中维护，并且会自动续期/过期。
    return (
        secrets.compare_digest(value, f"Bearer {API_TOKEN}")
        or secrets.compare_digest(value, f"Bearer {APP_API_TOKEN}")
        or bool(admin_session_user(headers))
    )


async def send_command(device_id, command):
    writer = connections.get(device_id)
    if writer is None or writer.is_closing():
        return False
    try:
        writer.write((command + "\n").encode("utf-8"))
        await writer.drain()
        return True
    except (ConnectionError, OSError):
        log.warning("command failed device=%s command=%s", device_id, command)
        return False


async def send_raw(device_id, payload):
    writer = connections.get(device_id)
    if writer is None or writer.is_closing():
        return False
    try:
        wire = str(payload).strip()
        if not wire:
            return False
        writer.write((wire + "\n").encode("utf-8"))
        await writer.drain()
        return True
    except (ConnectionError, OSError):
        log.warning("raw command failed device=%s", device_id)
        return False
def ota_release_info(version=None):
    """选择 OTA 固件：优先使用管理后台发布的版本，兼容旧环境变量配置。"""
    if version is None and OTA_FILE and OTA_VERSION:
        version = OTA_VERSION
        path = Path(OTA_FILE)
    else:
        catalog = load_firmware_catalog()
        releases = [item for item in catalog.get("releases", []) if item.get("published")]
        if version:
            releases = [item for item in releases if item.get("version") == version]
        if not releases:
            raise RuntimeError("OTA_NOT_CONFIGURED" if version is None else "OTA_VERSION_NOT_PUBLISHED")
        release = max(releases, key=lambda item: item.get("uploaded_at", ""))
        version = str(release.get("version", ""))
        path = firmware_path(version)
    if not path.is_file():
        raise RuntimeError("OTA_FILE_NOT_FOUND")
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return version, path, path.stat().st_size, digest.hexdigest()


def ota_file_info(version=None):
    _, path, size_bytes, sha256 = ota_release_info(version)
    return path, size_bytes, sha256


async def perform_ota(device_id, version, size_bytes, sha256):
    lock = ota_locks.setdefault(device_id, asyncio.Lock())
    async with lock:
        ota_status[device_id] = {"state": "starting", "version": version, "received_bytes": 0, "total_bytes": int(size_bytes), "error": None, "updated_at": now_iso()}
        writer = connections.get(device_id)
        ota_started = False
        try:
            selected_version, path, actual_size, actual_sha256 = ota_release_info(version)
            if writer is None:
                raise RuntimeError("DEVICE_OFFLINE")
            if version != selected_version or int(size_bytes) != actual_size or sha256.lower() != actual_sha256:
                raise RuntimeError("OTA_METADATA_MISMATCH")
            # 必须在发送 OTA_BEGIN 之前准备并清空回复队列。
            # ESP32 收到 OTA_BEGIN 后会立即返回 OTA_READY；如果先发送再清队列，
            # 这个快速回复会被误删，服务器随后就会错误报告 OTA_READY_TIMEOUT。
            inbox = ota_inbox.setdefault(device_id, asyncio.Queue())
            while not inbox.empty():
                inbox.get_nowait()
            writer.write(f"OTA_BEGIN {version} {actual_size} {actual_sha256}\n".encode())
            await writer.drain()
            ota_started = True
            ready = await wait_for_ota_reply(inbox, "OTA_READY", 10)
            if ready is None:
                raise RuntimeError("OTA_READY_TIMEOUT")
            ready_match = re.fullmatch(r"OTA_READY\s+(\d+)(?:\s+([A-Z]+))?", ready.strip(), re.I)
            if not ready_match:
                raise RuntimeError("OTA_READY_INVALID")
            # M100 的 UART/透传缓存实际比 ESP32 的 4096 字节声明更敏感。
            # 256 字节可以降低连续下行时的丢包概率，同时仍能在 App 的轮询窗口内完成。
            chunk_size = min(256, max(1, int(ready_match.group(1))))
            wire_mode = (ready_match.group(2) or "RAW").upper()
            ota_status[device_id].update({"state": "transferring", "updated_at": now_iso()})
            with path.open("rb") as stream:
                sent = 0
                while True:
                    # Cat.1 DTU 的串口下行缓存明显小于 ESP32 宣告的 4096 字节上限。
                    # 使用上方协商后的 256 字节，降低连续下行时的 DTU 丢包概率。
                    if connections.get(device_id) is not writer or writer.is_closing():
                        raise RuntimeError("DEVICE_OFFLINE")
                    chunk = stream.read(chunk_size)
                    if not chunk:
                        break
                    if wire_mode == "HEX":
                        writer.write(f"OTA_CHUNK_HEX {len(chunk)} {chunk.hex()}\n".encode())
                    else:
                        writer.write(f"OTA_CHUNK {len(chunk)}\n".encode())
                        writer.write(chunk)
                    await writer.drain()
                    sent += len(chunk)
                    ack = await wait_for_ota_reply(inbox, "OTA_ACK", 20)
                    ack_match = re.fullmatch(r"OTA_ACK\s+(\d+)", (ack or "").strip(), re.I)
                    if ack_match is None or int(ack_match.group(1)) != sent:
                        raise RuntimeError("OTA_ACK_TIMEOUT")
                    ota_status[device_id].update({"received_bytes": sent, "updated_at": now_iso()})
            ota_status[device_id].update({"state": "verifying", "updated_at": now_iso()})
            completed = await wait_for_ota_reply(inbox, "OTA_OK", 20)
            completed_match = re.fullmatch(r"OTA_OK\s+(.+)", (completed or "").strip(), re.I)
            if completed_match is None or completed_match.group(1).strip() != version:
                raise RuntimeError("OTA_COMPLETE_TIMEOUT")
            ota_status[device_id].update({"state": "completed", "received_bytes": actual_size, "updated_at": now_iso()})
            log.info("OTA transfer complete device=%s version=%s", device_id, version)
        except Exception as exc:
            if ota_started and connections.get(device_id) is writer and not writer.is_closing():
                try:
                    writer.write(b"OTA_CANCEL\n")
                    await writer.drain()
                except (ConnectionError, OSError):
                    pass
            ota_status[device_id].update({"state": "failed", "error": str(exc), "updated_at": now_iso()})
            log.error("OTA failed device=%s version=%s error=%s", device_id, version, exc)


async def wait_for_ota_reply(inbox, token, timeout):
    deadline = asyncio.get_running_loop().time() + timeout
    while True:
        remaining = deadline - asyncio.get_running_loop().time()
        if remaining <= 0:
            return None
        try:
            text = await asyncio.wait_for(inbox.get(), remaining)
        except asyncio.TimeoutError:
            return None
        normalized = text.strip()
        if normalized.upper().startswith("OTA_FAIL"):
            raise RuntimeError(normalized)
        if normalized.upper().startswith(token.upper()):
            return normalized


class ApiHandler(BaseHTTPRequestHandler):
    server_version = "VehicleGateway/1.0"
    sys_version = ""

    def log_message(self, fmt, *args):
        log.info("HTTP " + fmt, *args)

    def security_headers(self, content_type=""):
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Permissions-Policy", "camera=(), microphone=(), geolocation=()")
        if content_type.startswith("text/html"):
            # 后台当前仍为单文件页面，因此暂时允许同页脚本；外部资源仅放行固定 Leaflet CDN 和 OSM 瓦片。
            self.send_header(
                "Content-Security-Policy",
                "default-src 'self'; script-src 'self' 'unsafe-inline' https://unpkg.com; "
                "style-src 'self' 'unsafe-inline' https://unpkg.com; "
                "img-src 'self' data: blob: https://*.tile.openstreetmap.org; "
                "connect-src 'self'; object-src 'none'; base-uri 'self'; frame-ancestors 'none'; form-action 'self'",
            )

    def client_ip(self):
        peer = self.client_address[0]
        if peer in {"127.0.0.1", "::1"}:
            forwarded = self.headers.get("X-Real-IP", "").strip()
            if re.fullmatch(r"[0-9A-Fa-f:.]{3,45}", forwarded):
                return forwarded
        return peer

    def allow_command_request(self, limit=30, window_seconds=60):
        """Bound remote-control request bursts per real client IP."""
        client = self.client_ip()
        now = time.time()
        with command_attempt_lock:
            recent = [value for value in command_attempts.get(client, []) if now - value < window_seconds]
            if len(recent) >= limit:
                command_attempts[client] = recent
                return False
            recent.append(now)
            command_attempts[client] = recent
        return True

    def send_json(self, code, payload, headers=None):
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.security_headers("application/json")
        origin = self.headers.get("Origin", "")
        if origin in ADMIN_CORS_ORIGINS:
            self.send_header("Access-Control-Allow-Origin", origin)
            self.send_header("Access-Control-Allow-Credentials", "true")
            self.send_header("Vary", "Origin")
        for name, value in (headers or {}).items():
            self.send_header(name, value)
        self.end_headers()
        self.wfile.write(data)

    def send_file(self, path, content_type="application/octet-stream"):
        data = path.read_bytes()
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.security_headers(content_type)
        origin = self.headers.get("Origin", "")
        if origin in ADMIN_CORS_ORIGINS:
            self.send_header("Access-Control-Allow-Origin", origin)
            self.send_header("Access-Control-Allow-Credentials", "true")
            self.send_header("Vary", "Origin")
        if content_type.startswith("text/html"):
            self.send_header("Cache-Control", "no-store, no-cache, must-revalidate")
            self.send_header("Pragma", "no-cache")
        self.send_header("Content-Length", str(len(data)))
        if not content_type.startswith("text/html"):
            self.send_header("Content-Disposition", f'attachment; filename="{path.name}"')
        self.end_headers()
        self.wfile.write(data)

    def do_OPTIONS(self):
        origin = self.headers.get("Origin", "")
        self.send_response(204)
        if origin in ADMIN_CORS_ORIGINS:
            self.send_header("Access-Control-Allow-Origin", origin)
            self.send_header("Access-Control-Allow-Credentials", "true")
            self.send_header("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
            self.send_header("Access-Control-Allow-Headers", "Content-Type, X-Firmware-Version, X-Firmware-Notes, X-CSRF-Token")
            self.send_header("Access-Control-Max-Age", "600")
            self.send_header("Vary", "Origin")
        self.end_headers()

    def do_GET(self):
        parsed = urlparse(self.path)
        query = parse_qs(parsed.query)
        if parsed.path in {"/admin", "/admin/"}:
            # The admin UI is maintained as an independent project folder at
            # <project>/admin. Keep the server-local path as a deployment fallback.
            admin_page = Path(__file__).resolve().parent.parent / "admin" / "index.html"
            if not admin_page.is_file():
                admin_page = Path(__file__).with_name("admin") / "index.html"
            if admin_page.is_file():
                self.send_file(admin_page, "text/html; charset=utf-8")
            else:
                self.send_json(404, {"error": "admin_not_installed"})
            return
        if parsed.path == "/health":
            self.send_json(200, {"ok": True, "tcp_port": TCP_PORT})
            return
        if parsed.path == "/api/admin/session":
            session = admin_session_info(self.headers)
            if not session:
                self.send_json(401, {"error": "admin_unauthorized"})
                return
            self.send_json(200, {"ok": True, "username": session["username"], "csrf_token": session["csrf_token"]})
            return
        if parsed.path == "/api/admin/firmware/list":
            if not admin_session_user(self.headers):
                self.send_json(401, {"error": "admin_unauthorized"})
                return
            self.send_json(200, load_firmware_catalog())
            return
        if parsed.path == "/api/admin/firmware/download":
            username = admin_session_user(self.headers)
            if not username:
                self.send_json(401, {"error": "admin_unauthorized"})
                return
            try:
                version = query.get("version", [""])[0]
                path = firmware_path(version)
                if not path.is_file():
                    raise FileNotFoundError(version)
                audit_admin("firmware_download", username, version)
                self.send_file(path)
            except (ValueError, FileNotFoundError):
                self.send_json(404, {"error": "firmware_not_found"})
            return
        if parsed.path == "/api/admin/events":
            if not admin_session_user(self.headers):
                self.send_json(401, {"error": "admin_unauthorized"})
                return
            device_id = query.get("device_id", [None])[0]
            limit = max(1, min(500, int(query.get("limit", [100])[0])))
            with state_lock:
                items = []
                for current_id, item in state.get("devices", {}).items():
                    if device_id and current_id != device_id:
                        continue
                    for event in item.get("events", []):
                        items.append({"device_id": current_id, **event})
                items.sort(key=lambda item: item.get("timestamp", ""), reverse=True)
            self.send_json(200, {"events": items[:limit]})
            return
        if parsed.path == "/api/admin/raw-data":
            if not admin_session_user(self.headers):
                self.send_json(401, {"error": "admin_unauthorized"})
                return
            try:
                limit = max(1, min(500, int(query.get("limit", [200])[0])))
            except ValueError:
                limit = 200
            device_id = query.get("device_id", [None])[0]
            self.send_json(200, {"items": load_raw_frames(device_id, limit)})
            return
        if not authorized(self.headers):
            self.send_json(401, {"error": "unauthorized"})
            return
        if parsed.path == "/api/v1/devices":
            with state_lock:
                self.send_json(200, public_state_snapshot())
            return
        if parsed.path == "/api/v1/raw-data":
            try:
                limit = max(1, min(500, int(query.get("limit", [200])[0])))
            except ValueError:
                limit = 200
            device_id = query.get("device_id", [None])[0]
            self.send_json(200, {"items": load_raw_frames(device_id, limit)})
            return
        if parsed.path == "/api/v1/ota/manifest":
            try:
                version, _, size_bytes, sha256 = ota_release_info()
                self.send_json(200, {"version": version, "size_bytes": size_bytes, "sha256": sha256,
                                     "download_url": OTA_DOWNLOAD_URL or f"/api/v1/firmware/download?version={version}", "release_notes": OTA_RELEASE_NOTES})
            except RuntimeError as exc:
                self.send_json(503, {"error": str(exc)})
            return
        if parsed.path == "/api/v1/ota/status":
            device_id = query.get("device_id", [DEVICE_ID])[0]
            payload = ota_status.get(device_id) or {"state": "idle", "received_bytes": 0, "total_bytes": 0, "error": None}
            self.send_json(200, {"device_id": device_id, **payload})
            return
        if parsed.path == "/api/v1/firmware/releases":
            catalog = load_firmware_catalog()
            releases = [item for item in catalog.get("releases", []) if item.get("published")]
            self.send_json(200, {"releases": releases})
            return
        if parsed.path == "/api/v1/firmware/download":
            try:
                version = query.get("version", [""])[0]
                path = firmware_path(version)
                if not path.is_file():
                    raise FileNotFoundError(version)
                self.send_file(path)
            except (ValueError, FileNotFoundError):
                self.send_json(404, {"error": "firmware_not_found"})
            return
        if parsed.path in {"/api/v1/location", "/api/v1/track", "/api/v1/summary"}:
            device_id = query.get("device_id", [None])[0]
            with state_lock:
                if not device_id:
                    device_id = latest_device_id()
                item = state["devices"].get(device_id or "", {})
                if parsed.path == "/api/v1/location":
                    payload = {"device_id": device_id, "location": item.get("location")}
                elif parsed.path == "/api/v1/summary":
                    payload = {
                        "device_id": device_id,
                        "location": item.get("location"),
                        "total_mileage_m": round(float(item.get("total_mileage_m", 0.0)), 1),
                        "connected": device_is_online(device_id, item),
                        "last_seen": item.get("last_seen"),
                    }
                else:
                    try:
                        limit = max(1, min(2000, int(query.get("limit", [500])[0])))
                    except ValueError:
                        limit = 500
                    payload = {"device_id": device_id, "points": item.get("track", [])[-limit:]}
            self.send_json(200, payload)
            return
        if parsed.path == "/api/v1/hardware":
            device_id = query.get("device_id", [None])[0]
            with state_lock:
                if not device_id:
                    device_id = latest_device_id()
                item = state["devices"].get(device_id or "", {})
                self.send_json(200, {"device_id": device_id, "connected": device_is_online(device_id, item), "last_seen": item.get("last_seen"), "status": item.get("hardware_status")})
            return
        self.send_json(404, {"error": "not_found"})

    def do_POST(self):
        if self.path == "/api/admin/login":
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if length <= 0 or length > 4096:
                    raise ValueError("invalid request size")
                client_ip = self.client_ip()
                now = time.time()
                with login_failure_lock:
                    recent = [value for value in login_failures.get(client_ip, []) if now - value < 300]
                    login_failures[client_ip] = recent
                    if len(recent) >= 5:
                        self.send_json(429, {"error": "too_many_attempts"})
                        return
                body = json.loads(self.rfile.read(length))
                username = str(body.get("username", "")).strip()
                password = str(body.get("password", ""))
                users = load_admin_users().get("users", [])
                record = next((item for item in users if item.get("username") == username), None)
                password_record = record.get("password", {}) if record else DUMMY_ADMIN_PASSWORD_RECORD
                valid_password = password_matches(password, password_record)
                if not record or not valid_password:
                    with login_failure_lock:
                        login_failures.setdefault(client_ip, []).append(time.time())
                    audit_admin("login_failed", username or "unknown")
                    self.send_json(401, {"error": "invalid_credentials"})
                    return
                session_id = secrets.token_urlsafe(32)
                csrf_token = secrets.token_urlsafe(32)
                with admin_session_lock:
                    admin_sessions[session_id] = {"username": username, "csrf_token": csrf_token, "expires": time.time() + ADMIN_SESSION_TTL_SECONDS}
                with login_failure_lock:
                    login_failures.pop(client_ip, None)
                audit_admin("login", username)
                self.send_json(200, {"ok": True, "username": username, "csrf_token": csrf_token}, {"Set-Cookie": admin_cookie_value(session_id)})
            except (ValueError, json.JSONDecodeError):
                self.send_json(400, {"error": "invalid_request"})
            return
        if self.path == "/api/admin/logout":
            username = admin_mutation_user(self.headers)
            if not username:
                self.send_json(403, {"error": "admin_csrf_rejected"})
                return
            cookies = {item.strip().split("=", 1)[0]: item.strip().split("=", 1)[1] for item in self.headers.get("Cookie", "").split(";") if "=" in item}
            with admin_session_lock:
                admin_sessions.pop(cookies.get("admin_session", ""), None)
            audit_admin("logout", username)
            self.send_json(200, {"ok": True}, {"Set-Cookie": admin_cookie_value("", 0)})
            return
        if self.path == "/api/admin/command":
            username = admin_mutation_user(self.headers)
            if not username:
                self.send_json(403, {"error": "admin_csrf_rejected"})
                return
            try:
                length = int(self.headers.get("Content-Length", "0"))
                body = json.loads(self.rfile.read(length))
                command = str(body.get("command", "")).strip().upper()
                device_id = str(body.get("device_id", ""))
                allowed = {"REMOTE_UNLOCK", "REMOTE_LOCK", "STATE", "ALARM_ON", "ALARM_OFF"}
                if command not in allowed or not device_id:
                    raise ValueError("invalid command")
                # 管理后台的“找车”固定触发大蜂鸣器继电器，不随蓝牙连接状态变化。
                if tcp_loop is None:
                    raise ValueError("TCP_NOT_READY")
                future = asyncio.run_coroutine_threadsafe(send_command(device_id, command), tcp_loop)
                if not future.result(timeout=5):
                    raise ValueError("DEVICE_OFFLINE")
                append_raw_frame(device_id, "OUTBOUND", "4G", command)
                audit_admin("vehicle_command", username, f"{device_id}:{command}")
                self.send_json(200, {"ok": True, "command": command, "device_id": device_id})
            except Exception as exc:
                self.send_json(400, {"error": str(exc)})
            return
        if self.path == "/api/admin/raw-data/command":
            username = admin_mutation_user(self.headers)
            if not username:
                self.send_json(403, {"error": "admin_csrf_rejected"})
                return
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if length <= 0 or length > 16384:
                    raise ValueError("invalid request size")
                body = json.loads(self.rfile.read(length))
                device_id = str(body.get("device_id", "")).strip()
                payload = str(body.get("payload", "")).strip()
                transport = str(body.get("transport", "4G")).strip().upper()
                if not device_id or not payload or transport not in {"4G", "BLE"}:
                    raise ValueError("invalid raw command")
                if transport == "BLE":
                    # BLE forwarding is performed by the phone gateway; this server only owns 4G TCP.
                    raise ValueError("BLE_REQUIRES_PHONE_GATEWAY")
                if tcp_loop is None:
                    raise ValueError("TCP_NOT_READY")
                future = asyncio.run_coroutine_threadsafe(send_raw(device_id, payload), tcp_loop)
                if not future.result(timeout=5):
                    raise ValueError("DEVICE_OFFLINE")
                frame = append_raw_frame(device_id, "OUTBOUND", transport, payload)
                audit_admin("raw_command", username, f"{device_id}:{transport}:{payload[:120]}")
                self.send_json(200, {"ok": True, "frame": frame})
            except (ValueError, json.JSONDecodeError) as exc:
                self.send_json(400, {"error": str(exc)})
            return
        if self.path == "/api/v1/raw-data/command":
            if not authorized(self.headers):
                self.send_json(401, {"error": "unauthorized"})
                return
            if not self.allow_command_request():
                self.send_json(429, {"error": "too_many_commands"})
                return
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if length <= 0 or length > 16384:
                    raise ValueError("invalid request size")
                body = json.loads(self.rfile.read(length))
                device_id = str(body.get("device_id", "")).strip()
                payload = str(body.get("raw", body.get("payload", ""))).strip()
                transport = str(body.get("transport", "4G")).strip().upper()
                if not device_id or not payload or transport != "4G":
                    raise ValueError("invalid raw command")
                if tcp_loop is None:
                    raise ValueError("TCP_NOT_READY")
                future = asyncio.run_coroutine_threadsafe(send_raw(device_id, payload), tcp_loop)
                if not future.result(timeout=5):
                    raise ValueError("DEVICE_OFFLINE")
                frame = append_raw_frame(device_id, "OUTBOUND", transport, payload)
                self.send_json(200, {"ok": True, "frame": frame})
            except (ValueError, json.JSONDecodeError) as exc:
                self.send_json(400, {"error": str(exc)})
            return
        is_admin_endpoint = self.path in {
            "/api/admin/firmware/upload",
            "/api/admin/firmware/publish",
        }
        if is_admin_endpoint:
            username = admin_mutation_user(self.headers)
            if not username:
                self.send_json(403, {"error": "admin_csrf_rejected"})
                return
        elif not authorized(self.headers):
            self.send_json(401, {"error": "unauthorized"})
            return
        if self.path == "/api/admin/firmware/upload":
            try:
                version = self.headers.get("X-Firmware-Version", "").strip()
                # 自定义 HTTP Header 只能安全承载 ISO-8859-1 字符；后台前端用 encodeURIComponent 编码中文说明。
                notes = unquote(self.headers.get("X-Firmware-Notes", "").strip())
                path = firmware_path(version)
                length = int(self.headers.get("Content-Length", "0"))
                if length <= 0 or length > MAX_FIRMWARE_BYTES:
                    raise ValueError("invalid firmware size")
                payload = self.rfile.read(length)
                if len(payload) != length:
                    raise ValueError("incomplete upload")
                if len(payload) < 1024 or payload[0] != 0xE9:
                    raise ValueError("invalid esp32 firmware image")
                digest = hashlib.sha256(payload).hexdigest()
                FIRMWARE_DIR.mkdir(parents=True, exist_ok=True)
                temporary = path.with_suffix(".upload")
                temporary.write_bytes(payload)
                temporary.replace(path)
                catalog = load_firmware_catalog()
                releases = [item for item in catalog.get("releases", []) if item.get("version") != version]
                releases.append({
                    "version": version,
                    "size_bytes": length,
                    "sha256": digest,
                    "release_notes": notes,
                    "published": False,
                    "uploaded_at": now_iso(),
                    "download_url": f"/api/v1/firmware/download?version={version}",
                })
                save_firmware_catalog({"releases": sorted(releases, key=lambda item: item.get("uploaded_at", ""), reverse=True)})
                audit_admin("firmware_upload", username, version)
                self.send_json(201, {"ok": True, "version": version, "size_bytes": length, "sha256": digest, "published": False})
            except (ValueError, OSError) as exc:
                self.send_json(400, {"error": str(exc)})
            return
        if self.path == "/api/admin/firmware/publish":
            try:
                length = int(self.headers.get("Content-Length", "0"))
                body = json.loads(self.rfile.read(length))
                version = str(body.get("version", ""))
                firmware_path(version).stat()
                catalog = load_firmware_catalog()
                found = False
                for item in catalog.get("releases", []):
                    item["published"] = item.get("version") == version
                    found = found or item["published"]
                if not found:
                    raise ValueError("firmware_not_found")
                save_firmware_catalog(catalog)
                audit_admin("firmware_publish", username, version)
                self.send_json(200, {"ok": True, "version": version, "published": True})
            except (ValueError, FileNotFoundError, OSError, json.JSONDecodeError) as exc:
                self.send_json(400, {"error": str(exc)})
            return
        if self.path == "/api/v1/ota/start":
            # 固件更新已切换为手机热点直连 ESP32；4G 只负责车辆数据和控制指令。
            self.send_json(410, {"error": "OTA_WIFI_ONLY"})
            return
            """
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if length <= 0 or length > 4096:
                    raise ValueError("INVALID_REQUEST_SIZE")
                body = json.loads(self.rfile.read(length))
                device_id = str(body.get("device_id", ""))
                if not device_id or device_id not in connections:
                    raise ValueError("DEVICE_OFFLINE")
                if tcp_loop is None:
                    raise ValueError("TCP_NOT_READY")
                selected_version, _, actual_size, actual_sha256 = ota_release_info(str(body["version"]))
                if (selected_version != str(body["version"]) or actual_size != int(body["size_bytes"])
                        or actual_sha256 != str(body["sha256"]).lower()):
                    raise ValueError("OTA_METADATA_MISMATCH")
                ota_status[device_id] = {
                    "state": "queued",
                    "version": selected_version,
                    "received_bytes": 0,
                    "total_bytes": actual_size,
                    "error": None,
                    "updated_at": now_iso(),
                }
                future = asyncio.run_coroutine_threadsafe(
                    perform_ota(device_id, str(body["version"]), int(body["size_bytes"]), str(body["sha256"])),
                    tcp_loop,
                )
                # Validate/configure synchronously, but don't hold the HTTP request open for the whole image.
                future.add_done_callback(lambda done: log.error("OTA failed: %s", done.exception()) if done.exception() else None)
                self.send_json(202, {"ok": True, "status": "accepted"})
            except Exception as exc:
                self.send_json(400, {"error": str(exc)})
            return
            """
        if self.path == "/api/v1/find":
            if not self.allow_command_request():
                self.send_json(429, {"error": "too_many_commands"})
                return
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if length <= 0 or length > 4096:
                    raise ValueError("INVALID_REQUEST_SIZE")
                body = json.loads(self.rfile.read(length))
                device_id = str(body.get("device_id", ""))
                action = str(body.get("action", "start")).strip().lower()
                command = "ALARM_ON" if action in {"start", "on", "1"} else "ALARM_OFF"
                if not device_id:
                    raise ValueError("DEVICE_ID_REQUIRED")
                if tcp_loop is None:
                    raise ValueError("TCP_NOT_READY")
                future = asyncio.run_coroutine_threadsafe(send_command(device_id, command), tcp_loop)
                if not future.result(timeout=5):
                    raise ValueError("DEVICE_OFFLINE")
                self.send_json(200, {"ok": True, "command": command, "sent_to": [device_id]})
            except Exception as exc:
                self.send_json(400, {"error": str(exc)})
            return
        if self.path != "/api/v1/command":
            self.send_json(404, {"error": "not_found"})
            return
        if not self.allow_command_request():
            self.send_json(429, {"error": "too_many_commands"})
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if length <= 0 or length > 4096:
                raise ValueError("INVALID_REQUEST_SIZE")
            body = json.loads(self.rfile.read(length))
            command = str(body.get("command", "")).strip().upper()
            device_id = body.get("device_id")
            allowed = {"REMOTE_UNLOCK", "REMOTE_LOCK", "STATE", "ALARM_ON", "ALARM_OFF"}
            if command not in allowed:
                raise ValueError("invalid command")
            if device_id:
                targets = [device_id]
            else:
                target = latest_device_id()
                targets = [target] if target else []
            sent = []
            for target in targets:
                if tcp_loop is not None:
                    future = asyncio.run_coroutine_threadsafe(
                        send_command(target, command), tcp_loop
                    )
                    if future.result(timeout=5):
                        sent.append(target)
            if not sent:
                raise ValueError("DEVICE_OFFLINE")
            self.send_json(200, {"ok": True, "command": command, "sent_to": sent})
        except Exception as exc:
            self.send_json(400, {"error": str(exc)})

    def do_DELETE(self):
        username = admin_mutation_user(self.headers)
        if not username:
            self.send_json(403, {"error": "admin_csrf_rejected"})
            return
        parsed = urlparse(self.path)
        if parsed.path != "/api/admin/firmware":
            self.send_json(404, {"error": "not_found"})
            return
        version = parse_qs(parsed.query).get("version", [""])[0]
        try:
            path = firmware_path(version)
            path.unlink(missing_ok=True)
            catalog = load_firmware_catalog()
            catalog["releases"] = [item for item in catalog.get("releases", []) if item.get("version") != version]
            save_firmware_catalog(catalog)
            audit_admin("firmware_delete", username, version)
            self.send_json(200, {"ok": True, "version": version})
        except (ValueError, OSError) as exc:
            self.send_json(400, {"error": str(exc)})


async def process_device_record(device_id, record):
    """Process one complete UART/DTU text record without relying on TCP packet boundaries."""
    text = record.replace("\x00", "").strip()
    if not text:
        return
    log.info("device=%s record_type=%s bytes=%d", device_id, recognize_raw_type(text), len(text.encode("utf-8")))
    append_raw_frame(device_id, "INBOUND", "4G", text)
    inbox = ota_inbox.get(device_id)
    if inbox is not None:
        await inbox.put(text)
    for longitude, latitude in parse_locations(text):
        record_location(device_id, longitude, latitude)
    hardware_status = parse_hardware_status(text)
    with state_lock:
        item = state["devices"].setdefault(device_id, {})
        old_status = item.get("hardware_status") or {}
        item.update({"connected": True, "last_seen": now_iso(), "last_data": text[-4096:]})
        if hardware_status is not None:
            item["hardware_status"] = hardware_status
            watched_keys = ("mode", "power", "air", "rdy", "large_relay", "ota")
            if any(old_status.get(key) != hardware_status.get(key) for key in watched_keys):
                events = item.setdefault("events", [])
                events.append({
                    "type": "hardware_status",
                    "mode": hardware_status.get("mode"),
                    "power": hardware_status.get("power"),
                    "air": hardware_status.get("air"),
                    "rdy": hardware_status.get("rdy"),
                    "large_relay": hardware_status.get("large_relay"),
                    "ota": hardware_status.get("ota"),
                    "timestamp": hardware_status.get("updated_at", now_iso()),
                })
                del events[:-500]
        save_state()


async def handle_client(reader, writer):
    peer = writer.get_extra_info("peername")
    # 当前项目只有一辆车。不能使用 TCP 临时端口作为设备 ID，
    # 否则 4G 模块每次重连都会在后台生成一条“新设备”脏记录。
    device_id = DEVICE_ID
    if TCP_DEVICE_TOKEN:
        try:
            registration = await asyncio.wait_for(reader.readline(), timeout=15.0)
            if len(registration) > 512:
                raise ValueError("registration too long")
            supplied = registration.decode("utf-8", errors="strict").strip()
            expected_space = f"AUTH {TCP_DEVICE_TOKEN}"
            expected_comma = f"AUTH,{TCP_DEVICE_TOKEN}"
            if not (secrets.compare_digest(supplied, expected_space) or secrets.compare_digest(supplied, expected_comma)):
                raise ValueError("invalid device registration")
        except (asyncio.TimeoutError, UnicodeDecodeError, ValueError):
            log.warning("device authentication rejected peer=%s", peer)
            writer.close()
            await writer.wait_closed()
            return
    # 开启内核 TCP 保活，避免基站切换/断电后半开连接长期占用唯一设备会话。
    transport_socket = writer.get_extra_info("socket")
    if transport_socket is not None:
        try:
            transport_socket.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
            transport_socket.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPIDLE, 90)
            transport_socket.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPINTVL, 30)
            transport_socket.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPCNT, 3)
        except (AttributeError, OSError):
            log.warning("cannot configure TCP keepalive peer=%s", peer)

    previous_writer = connections.get(device_id)
    if previous_writer is not None and previous_writer is not writer:
        # 活跃设备连接存在时拒绝后来者，避免公网扫描连接抢占真实 DTU 会话。
        with state_lock:
            last_seen = state.get("devices", {}).get(device_id, {}).get("last_seen")
        try:
            recently_seen = (
                last_seen is not None
                and (datetime.now(timezone.utc) - datetime.fromisoformat(last_seen)).total_seconds() < 130
            )
        except (TypeError, ValueError):
            recently_seen = False
        if not previous_writer.is_closing() and recently_seen:
            log.warning("rejecting duplicate device connection peer=%s", peer)
            writer.close()
            await writer.wait_closed()
            return
        previous_writer.close()
    connections[device_id] = writer
    ota_inbox[device_id] = asyncio.Queue()
    with state_lock:
        state["devices"].setdefault(device_id, {})
        state["devices"][device_id].update({"connected": True, "last_seen": now_iso()})
        save_state()
    log.info("device connected: %s peer=%s", device_id, peer)
    text_buffer = ""
    try:
        while True:
            try:
                # 有换行的 ESP32 回复立即处理；DTU 固定定位格式如果没有换行，
                # 在串口静默 1 秒后作为一条完整记录处理。
                data = await asyncio.wait_for(reader.read(4096), timeout=1.0)
            except asyncio.TimeoutError:
                if text_buffer:
                    await process_device_record(device_id, text_buffer)
                    text_buffer = ""
                continue
            if not data:
                if text_buffer:
                    await process_device_record(device_id, text_buffer)
                break
            text_buffer += data.decode("utf-8", errors="replace")
            # 任何 TCP 数据（包括二进制心跳）都说明 4G 会话仍然活跃。
            with state_lock:
                item = state["devices"].setdefault(device_id, {})
                item.update({"connected": True, "last_seen": now_iso()})
                save_state()
            while True:
                separator = re.search(r"[\r\n]", text_buffer)
                if separator is None:
                    break
                record = text_buffer[:separator.start()]
                text_buffer = text_buffer[separator.end():].lstrip("\r\n")
                await process_device_record(device_id, record)
            if len(text_buffer) > 8192:
                await process_device_record(device_id, text_buffer)
                text_buffer = ""
    except Exception:
        log.exception("device error: %s", device_id)
    finally:
        is_current = connections.get(device_id) is writer
        if is_current:
            inbox = ota_inbox.get(device_id)
            if inbox is not None:
                await inbox.put("OTA_FAIL DEVICE_DISCONNECTED")
            connections.pop(device_id, None)
            ota_inbox.pop(device_id, None)
            with state_lock:
                state["devices"].setdefault(device_id, {}).update({"connected": False, "last_seen": now_iso()})
                save_state()
        writer.close()
        await writer.wait_closed()
        log.info("device disconnected: %s", device_id)


async def run_tcp():
    if not TCP_DEVICE_TOKEN:
        log.warning("TCP device authentication is in compatibility mode; configure VEHICLE_TCP_DEVICE_TOKEN and DTU registration data")
    server = await asyncio.start_server(handle_client, TCP_HOST, TCP_PORT)
    log.info("TCP listening on %s:%d", TCP_HOST, TCP_PORT)
    async with server:
        await server.serve_forever()


def run_http():
    server = ThreadingHTTPServer((HTTP_HOST, HTTP_PORT), ApiHandler)
    log.info("HTTP API listening on %s:%d", HTTP_HOST, HTTP_PORT)
    server.serve_forever()


def main():
    global tcp_loop
    load_state()
    threading.Thread(target=run_http, daemon=True).start()
    tcp_loop = asyncio.new_event_loop()
    asyncio.set_event_loop(tcp_loop)
    tcp_loop.run_until_complete(run_tcp())


if __name__ == "__main__":
    main()
