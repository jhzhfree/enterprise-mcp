#!/usr/bin/env python3
"""Create isolated demo operator credentials. Existing local configuration is reused."""
import json
import os
import secrets
import sys
import tempfile
from datetime import datetime, timedelta, timezone
from pathlib import Path


def write_new(path, contents):
    descriptor, temporary = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(descriptor, "w", encoding="utf-8") as handle:
            handle.write(contents)
        try:
            os.link(temporary, path)
        except FileExistsError:
            pass
    finally:
        os.unlink(temporary)


def operator(slug, name, role, expires_at):
    return {
        "slug": slug,
        "name": name,
        "role": role,
        "secret": f"emp_{secrets.token_hex(16)}.{secrets.token_urlsafe(32)}",
        "expiresAt": expires_at,
    }


def main():
    directory = Path(sys.argv[1])
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    identity = directory / "operators.json"
    settings = directory / "database.env"
    if not settings.exists():
        write_new(settings, "\n".join(
            f"{name}={secrets.token_urlsafe(32)}"
            for name in ("EMP_DB_PASSWORD", "EMP_DB_ROOT_PASSWORD", "EMP_KEY_PEPPER")
        ) + "\n")
    if os.environ.get("EMP_ENABLE_WRITES") == "true":
        write_key = directory / "write-data.key"
        if not write_key.exists():
            write_new(write_key, secrets.token_urlsafe(32) + "\n")
    if not identity.exists():
        expiry = (datetime.now(timezone.utc) + timedelta(days=365)).isoformat()
        seeds = [
            {
                "slug": tenant,
                "name": title,
                "operators": [
                    operator("author", "配置开发者", "AUTHOR", expiry),
                    operator("reviewer", "发布审核人", "REVIEWER", expiry),
                    operator("auditor", "安全审计员", "AUDITOR", expiry),
                ],
            }
            for tenant, title in (("acme", "Acme 运维"), ("nova", "Nova 运维"))
        ]
        write_new(identity, json.dumps(seeds, ensure_ascii=False, indent=2) + "\n")


if __name__ == "__main__":
    main()
