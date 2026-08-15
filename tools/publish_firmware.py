"""Upload, publish and verify one ESP32 firmware image through the production admin API."""

import hashlib
import os
from pathlib import Path
from urllib.parse import quote

import requests


def require(response, expected):
    if response.status_code != expected:
        raise RuntimeError(f"{response.request.method} {response.url}: HTTP {response.status_code} {response.text[:160]}")
    return response


def main():
    base = os.getenv("VEHICLE_API_BASE", "http://127.0.0.1:5012").rstrip("/")
    version = os.environ["VEHICLE_FIRMWARE_VERSION"]
    path = Path(os.environ["VEHICLE_FIRMWARE_FILE"])
    payload = path.read_bytes()
    expected_sha256 = hashlib.sha256(payload).hexdigest()
    session = requests.Session()
    login = require(
        session.post(
            f"{base}/api/admin/login",
            json={"username": os.environ["VEHICLE_ADMIN_USERNAME"], "password": os.environ["VEHICLE_ADMIN_PASSWORD"]},
            timeout=15,
        ),
        200,
    ).json()
    csrf_headers = {"X-CSRF-Token": login["csrf_token"]}
    uploaded = require(
        session.post(
            f"{base}/api/admin/firmware/upload",
            headers={
                **csrf_headers,
                "Content-Type": "application/octet-stream",
                "X-Firmware-Version": version,
                "X-Firmware-Notes": quote(os.getenv("VEHICLE_FIRMWARE_NOTES", "稳定性与通信修复"), safe=""),
            },
            data=payload,
            timeout=60,
        ),
        201,
    ).json()
    if uploaded.get("sha256") != expected_sha256:
        raise RuntimeError("uploaded firmware hash mismatch")
    require(session.post(f"{base}/api/admin/firmware/publish", headers=csrf_headers, json={"version": version}, timeout=15), 200)
    downloaded = require(session.get(f"{base}/api/admin/firmware/download?version={quote(version)}", timeout=60), 200).content
    if hashlib.sha256(downloaded).hexdigest() != expected_sha256:
        raise RuntimeError("downloaded firmware hash mismatch")
    print("published", version, "bytes", len(payload), "sha256", expected_sha256)


if __name__ == "__main__":
    main()
