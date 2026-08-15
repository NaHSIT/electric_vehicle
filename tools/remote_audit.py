"""Read-only production audit. Credentials are supplied through environment variables."""

import os

import paramiko


def main():
    host = os.environ["VEHICLE_SSH_HOST"]
    username = os.getenv("VEHICLE_SSH_USER", "root")
    password = os.getenv("VEHICLE_SSH_PASSWORD")
    key_filename = os.getenv("VEHICLE_SSH_KEY", os.path.expanduser("~/.ssh/id_rsa"))
    commands = [
        ("service", "systemctl is-active vehicle-gateway; systemctl show vehicle-gateway -p MainPID -p ActiveEnterTimestamp -p FragmentPath --no-pager; ps -o user=,group=,pid=,cmd= -p $(systemctl show vehicle-gateway -p MainPID --value)"),
        ("ports", "ss -ltnp | grep -E ':(5011|5012)\\b' || true"),
        ("all-listeners", "ss -lntup"),
        ("ssh-policy", "sshd -T 2>/dev/null | grep -E '^(permitrootlogin|passwordauthentication|pubkeyauthentication|maxauthtries|permitemptypasswords|x11forwarding) ' || true"),
        ("firewall", "(ufw status verbose 2>/dev/null || true); (systemctl is-active fail2ban 2>/dev/null || true)"),
        ("nginx", "nginx -t 2>&1"),
        ("health", "curl -fsS http://127.0.0.1:5012/health"),
        (
            "files",
            "sha256sum /opt/vehicle-gateway/vehicle_gateway.py /opt/vehicle-gateway/admin/index.html 2>/dev/null || true; "
            "grep -nE 'DEVICE_ID|process_device_record|OTA_COMPLETE_TIMEOUT|VEHICLE_ADMIN_PASSWORD' "
            "/opt/vehicle-gateway/vehicle_gateway.py 2>/dev/null | head -20",
        ),
        (
            "env-keys",
            "if test -f /etc/vehicle-gateway.env; then stat -c '%a %U:%G %n' /etc/vehicle-gateway.env; "
            "cut -d= -f1 /etc/vehicle-gateway.env | sed '/^#/d;/^$/d'; else echo MISSING_ENV; fi",
        ),
        (
            "state",
            "python3 -c \"import json; p='/var/lib/vehicle-gateway/state.json'; d=json.load(open(p)); "
            "print('devices',len(d.get('devices',{}))); "
            "[(print(k, 'connected='+str(v.get('connected')), 'last_seen='+str(v.get('last_seen')), "
            "'has_location='+str(bool(v.get('location'))), "
            "'mode='+str((v.get('hardware_status') or {}).get('mode')))) "
            "for k,v in d.get('devices',{}).items()]\" 2>/dev/null || true",
        ),
        ("firmware", "find /var/lib/vehicle-gateway/firmware -maxdepth 1 -type f -printf '%f %s bytes\\n' 2>/dev/null | sort"),
        ("logs", "journalctl -u vehicle-gateway -n 50 --no-pager -o short-iso 2>/dev/null | tail -50"),
    ]
    client = paramiko.SSHClient()
    client.load_system_host_keys()
    known_hosts = os.getenv("VEHICLE_SSH_KNOWN_HOSTS", "")
    if known_hosts:
        client.load_host_keys(known_hosts)
    client.set_missing_host_key_policy(paramiko.RejectPolicy())
    client.connect(
        host, username=username, password=password,
        key_filename=key_filename if os.path.isfile(key_filename) else None,
        timeout=15, allow_agent=False, look_for_keys=False,
    )
    try:
        for title, command in commands:
            print(f"---{title}")
            _, stdout, stderr = client.exec_command(command, timeout=30)
            output = stdout.read().decode("utf-8", "replace") + stderr.read().decode("utf-8", "replace")
            print(output.rstrip())
    finally:
        client.close()


if __name__ == "__main__":
    main()
