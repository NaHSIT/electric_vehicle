"""Atomically deploy the gateway, admin UI, systemd unit and Nginx config."""

import os
import posixpath
import shlex
import base64
import hashlib

import paramiko


ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


class PinnedHostKeyPolicy(paramiko.MissingHostKeyPolicy):
    """Accept an unknown SSH host only when its SHA-256 fingerprint was supplied explicitly."""

    def __init__(self, expected):
        self.expected = expected.removeprefix("SHA256:").rstrip("=")

    def missing_host_key(self, client, hostname, key):
        actual = base64.b64encode(hashlib.sha256(key.asbytes()).digest()).decode("ascii").rstrip("=")
        if not self.expected or not secrets_compare(actual, self.expected):
            raise paramiko.SSHException(f"SSH host key verification failed for {hostname}")
        client.get_host_keys().add(hostname, key.get_name(), key)


def secrets_compare(left, right):
    import hmac
    return hmac.compare_digest(left, right)


def safe_env_value(name, value):
    if not value or any(character in value for character in "\r\n\x00"):
        raise ValueError(f"{name} is empty or contains an unsafe control character")
    return value


def run(client, command):
    _, stdout, stderr = client.exec_command(command, timeout=60)
    output = stdout.read().decode("utf-8", "replace")
    error = stderr.read().decode("utf-8", "replace")
    code = stdout.channel.recv_exit_status()
    if code:
        raise RuntimeError(f"remote command failed ({code}): {command}\n{output}{error}")
    return output + error


def upload(sftp, local_path, remote_path, mode):
    sftp.put(os.path.join(ROOT, local_path), remote_path)
    sftp.chmod(remote_path, mode)


def main():
    host = os.environ["VEHICLE_SSH_HOST"]
    username = os.getenv("VEHICLE_SSH_USER", "root")
    password = os.getenv("VEHICLE_SSH_PASSWORD")
    key_filename = os.getenv("VEHICLE_SSH_KEY", str(os.path.expanduser("~/.ssh/id_rsa")))
    if password:
        password = safe_env_value("VEHICLE_SSH_PASSWORD", password)
    api_token = safe_env_value("VEHICLE_API_TOKEN", os.environ["VEHICLE_API_TOKEN"])
    app_api_token = safe_env_value("VEHICLE_APP_API_TOKEN", os.getenv("VEHICLE_APP_API_TOKEN", api_token))
    tcp_device_token = os.getenv("VEHICLE_TCP_DEVICE_TOKEN", "")
    if any(character in tcp_device_token for character in "\r\n\x00"):
        raise ValueError("VEHICLE_TCP_DEVICE_TOKEN contains an unsafe control character")
    admin_user = os.getenv("VEHICLE_ADMIN_USERNAME", "admin")
    nginx_name = os.getenv("VEHICLE_NGINX_NAME", "vehicle-gateway")
    nginx_source = os.getenv("VEHICLE_NGINX_SOURCE", "server/nginx.example.conf")
    admin_password = safe_env_value("VEHICLE_ADMIN_PASSWORD", os.environ["VEHICLE_ADMIN_PASSWORD"])

    client = paramiko.SSHClient()
    client.load_system_host_keys()
    known_hosts = os.getenv("VEHICLE_SSH_KNOWN_HOSTS", "")
    if known_hosts:
        client.load_host_keys(known_hosts)
    fingerprint = os.getenv("VEHICLE_SSH_HOST_KEY_SHA256", "")
    client.set_missing_host_key_policy(PinnedHostKeyPolicy(fingerprint) if fingerprint else paramiko.RejectPolicy())
    client.connect(
        host, username=username, password=password,
        key_filename=key_filename if os.path.isfile(key_filename) else None,
        timeout=15, allow_agent=False, look_for_keys=False,
    )
    try:
        run(client, "install -d -m 700 /opt/vehicle-gateway/admin /opt/vehicle-gateway/backups /var/lib/vehicle-gateway/firmware")
        sftp = client.open_sftp()
        try:
            upload(sftp, "server/vehicle_gateway.py", "/opt/vehicle-gateway/vehicle_gateway.py.new", 0o700)
            upload(sftp, "admin/index.html", "/opt/vehicle-gateway/admin/index.html.new", 0o644)
            upload(sftp, "server/vehicle-gateway.service", "/etc/systemd/system/vehicle-gateway.service.new", 0o644)
            upload(sftp, nginx_source, f"/etc/nginx/sites-available/{nginx_name}.new", 0o644)
            env_text = "\n".join(
                [
                    f"VEHICLE_API_TOKEN={api_token}",
                    f"VEHICLE_APP_API_TOKEN={app_api_token}",
                    f"VEHICLE_TCP_DEVICE_TOKEN={tcp_device_token}",
                    f"VEHICLE_ADMIN_USERNAME={admin_user}",
                    f"VEHICLE_ADMIN_PASSWORD={admin_password}",
                    "VEHICLE_TCP_PORT=5011",
                    "VEHICLE_HTTP_PORT=5012",
                    "VEHICLE_HTTP_HOST=127.0.0.1",
                    "VEHICLE_DEVICE_ID=niu-g0",
                    "VEHICLE_ADMIN_SESSION_TTL=28800",
                    "VEHICLE_ONLINE_TIMEOUT=150",
                    "",
                ]
            )
            with sftp.open("/etc/vehicle-gateway.env.new", "w") as stream:
                stream.write(env_text)
            sftp.chmod("/etc/vehicle-gateway.env.new", 0o600)
        finally:
            sftp.close()

        deploy = f"""
set -eu
stamp=$(date +%Y%m%d-%H%M%S)
getent passwd vehicle-gateway >/dev/null || useradd --system --home /nonexistent --shell /usr/sbin/nologin vehicle-gateway
install -d -m 750 -o root -g vehicle-gateway /opt/vehicle-gateway /opt/vehicle-gateway/admin
install -d -m 700 -o vehicle-gateway -g vehicle-gateway /var/lib/vehicle-gateway /var/lib/vehicle-gateway/firmware /var/log/vehicle-gateway
cp -a /opt/vehicle-gateway/vehicle_gateway.py /opt/vehicle-gateway/backups/vehicle_gateway.py.$stamp 2>/dev/null || true
cp -a /opt/vehicle-gateway/admin/index.html /opt/vehicle-gateway/backups/admin-index.html.$stamp 2>/dev/null || true
cp -a /etc/systemd/system/vehicle-gateway.service /opt/vehicle-gateway/backups/vehicle-gateway.service.$stamp 2>/dev/null || true
cp -a /etc/nginx/sites-available/{nginx_name} /opt/vehicle-gateway/backups/{nginx_name}.nginx.$stamp 2>/dev/null || true
cp -a /etc/vehicle-gateway.env /opt/vehicle-gateway/backups/vehicle-gateway.env.$stamp 2>/dev/null || true
python3 -m py_compile /opt/vehicle-gateway/vehicle_gateway.py.new
install -m 750 -o root -g vehicle-gateway /opt/vehicle-gateway/vehicle_gateway.py.new /opt/vehicle-gateway/vehicle_gateway.py
install -m 640 -o root -g vehicle-gateway /opt/vehicle-gateway/admin/index.html.new /opt/vehicle-gateway/admin/index.html
install -m 644 /etc/systemd/system/vehicle-gateway.service.new /etc/systemd/system/vehicle-gateway.service
install -m 600 /etc/vehicle-gateway.env.new /etc/vehicle-gateway.env
install -m 644 /etc/nginx/sites-available/{nginx_name}.new /etc/nginx/sites-available/{nginx_name}
chown -R vehicle-gateway:vehicle-gateway /var/lib/vehicle-gateway /var/log/vehicle-gateway
ln -sfn /etc/nginx/sites-available/{nginx_name} /etc/nginx/sites-enabled/{nginx_name}
systemctl daemon-reload
nginx -t
systemctl restart vehicle-gateway
systemctl reload nginx
sleep 2
systemctl is-active --quiet vehicle-gateway
curl -fsS http://127.0.0.1:5012/health
stat -c '%a %U:%G %n' /etc/vehicle-gateway.env
sha256sum /opt/vehicle-gateway/vehicle_gateway.py /opt/vehicle-gateway/admin/index.html
"""
        print(run(client, deploy).rstrip())
    finally:
        client.close()


if __name__ == "__main__":
    main()
