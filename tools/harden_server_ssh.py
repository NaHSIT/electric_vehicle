"""Safely harden SSH only after proving public-key access works."""

import os
from pathlib import Path

import paramiko


HOST = os.environ["VEHICLE_SSH_HOST"]
USER = os.getenv("VEHICLE_SSH_USER", "root")
PASSWORD = os.environ["VEHICLE_SSH_PASSWORD"]
PRIVATE_KEY = Path(os.getenv("VEHICLE_SSH_KEY", str(Path.home() / ".ssh" / "id_rsa")))
PUBLIC_KEY = Path(str(PRIVATE_KEY) + ".pub")


def client(password=None, key_filename=None):
    connection = paramiko.SSHClient()
    connection.load_system_host_keys()
    connection.set_missing_host_key_policy(paramiko.RejectPolicy())
    connection.connect(
        HOST,
        username=USER,
        password=password,
        key_filename=str(key_filename) if key_filename else None,
        timeout=15,
        allow_agent=False,
        look_for_keys=False,
    )
    return connection


def run(connection, command):
    _, stdout, stderr = connection.exec_command(command, timeout=30)
    output = stdout.read().decode("utf-8", "replace")
    error = stderr.read().decode("utf-8", "replace")
    code = stdout.channel.recv_exit_status()
    if code:
        raise RuntimeError(f"command failed ({code}): {error or output}")
    return output


def install_public_key(connection):
    # OpenSSH 公钥主体为 ASCII，但末尾注释允许 UTF-8（例如中文电脑名）。
    public_key = PUBLIC_KEY.read_text(encoding="utf-8").strip()
    if not public_key.startswith(("ssh-rsa ", "ssh-ed25519 ", "ecdsa-sha2-")):
        raise RuntimeError("unsupported local SSH public key")
    sftp = connection.open_sftp()
    try:
        try:
            existing = sftp.open("/root/.ssh/authorized_keys", "r").read().decode("utf-8", "replace")
        except OSError:
            existing = ""
        if public_key not in existing.splitlines():
            run(connection, "install -d -m 700 /root/.ssh")
            with sftp.open("/root/.ssh/authorized_keys", "a") as stream:
                stream.write(("" if existing.endswith("\n") or not existing else "\n") + public_key + "\n")
        run(connection, "chmod 700 /root/.ssh; chmod 600 /root/.ssh/authorized_keys")
    finally:
        sftp.close()


def apply_hardening(connection):
    config = (
        "PermitRootLogin prohibit-password\n"
        "PasswordAuthentication no\n"
        "KbdInteractiveAuthentication no\n"
        "PubkeyAuthentication yes\n"
        "PermitEmptyPasswords no\n"
        "MaxAuthTries 3\n"
        "X11Forwarding no\n"
    )
    sftp = connection.open_sftp()
    try:
        with sftp.open("/etc/ssh/sshd_config.d/99-vehicle-hardening.conf.new", "w") as stream:
            stream.write(config)
    finally:
        sftp.close()
    run(
        connection,
        "set -eu; cp -a /etc/ssh/sshd_config.d/99-vehicle-hardening.conf "
        "/etc/ssh/sshd_config.d/99-vehicle-hardening.conf.bak 2>/dev/null || true; "
        "install -m 600 /etc/ssh/sshd_config.d/99-vehicle-hardening.conf.new "
        "/etc/ssh/sshd_config.d/99-vehicle-hardening.conf; sshd -t; systemctl reload ssh",
    )


def rollback(connection):
    run(
        connection,
        "if test -f /etc/ssh/sshd_config.d/99-vehicle-hardening.conf.bak; then "
        "mv /etc/ssh/sshd_config.d/99-vehicle-hardening.conf.bak /etc/ssh/sshd_config.d/99-vehicle-hardening.conf; "
        "else rm -f /etc/ssh/sshd_config.d/99-vehicle-hardening.conf; fi; sshd -t; systemctl reload ssh",
    )


def main():
    if not PRIVATE_KEY.is_file() or not PUBLIC_KEY.is_file():
        raise RuntimeError("local SSH key pair is missing")
    original = client(password=PASSWORD)
    try:
        install_public_key(original)
        probe = client(key_filename=PRIVATE_KEY)
        probe.close()
        apply_hardening(original)
        try:
            verified = client(key_filename=PRIVATE_KEY)
            policy = run(
                verified,
                "sshd -T | grep -E '^(permitrootlogin|passwordauthentication|maxauthtries|x11forwarding) '",
            )
            verified.close()
        except Exception:
            rollback(original)
            raise
    finally:
        original.close()
    print(policy.strip())


if __name__ == "__main__":
    main()
