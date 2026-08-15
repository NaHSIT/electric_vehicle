"""Production HTTPS/API/admin smoke test without printing credentials."""

import os

import requests


def require(response, expected=200):
    if response.status_code != expected:
        raise RuntimeError(f"{response.request.method} {response.url}: HTTP {response.status_code} {response.text[:160]}")
    return response.json()


def main():
    base = os.getenv("VEHICLE_API_BASE", "http://127.0.0.1:5012").rstrip("/")
    token = os.environ["VEHICLE_API_TOKEN"]
    session = requests.Session()
    session.headers["Authorization"] = f"Bearer {token}"
    health = require(session.get(f"{base}/health", timeout=15))
    devices = require(session.get(f"{base}/api/v1/devices", timeout=15))
    hardware = require(session.get(f"{base}/api/v1/hardware?device_id=niu-g0", timeout=15))
    releases = require(session.get(f"{base}/api/v1/firmware/releases", timeout=15))
    print("health", health.get("ok"), "tcp", health.get("tcp_port"))
    print("devices", len(devices.get("devices", {})))
    print("niu-g0-connected", hardware.get("connected"), "mode", (hardware.get("status") or {}).get("mode"))
    print("published-releases", len(releases.get("releases", [])))

    admin = requests.Session()
    login = require(
        admin.post(
            f"{base}/api/admin/login",
            json={"username": os.environ["VEHICLE_ADMIN_USERNAME"], "password": os.environ["VEHICLE_ADMIN_PASSWORD"]},
            timeout=15,
        )
    )
    require(admin.get(f"{base}/api/admin/session", timeout=15))
    admin_page = admin.get(f"{base}/admin", timeout=15)
    if admin_page.status_code != 200 or "爱马士管理后台" not in admin_page.text:
        raise RuntimeError("admin page verification failed")
    print("admin-session", bool(login.get("ok")), "admin-page", admin_page.status_code)


if __name__ == "__main__":
    main()
