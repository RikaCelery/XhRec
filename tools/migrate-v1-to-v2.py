#!/usr/bin/env python3
"""Best-effort XhRec 1.x -> 2.0 configuration migration helper.

Default mode is offline and conservative:
  * read a 1.x directory (list.conf, users.txt, xhrec.json)
  * write NEW files under --out (never touch the 1.x files or an existing 2.x catalog)
  * do not write rooms.json because v1 stores channel slugs while 2.x XHamsterLive rooms
    need the platform's numeric channel id.  Those are resolved by the running 2.x server.

Use --apply AFTER XhRec 2.x is running with the generated platform config to send each
planned room through the public 2.x API.  Every migration is reported; failures never
delete or overwrite anything.
"""
from __future__ import annotations

import argparse
import json
import os
import shlex
import sys
import urllib.error
import urllib.parse
import urllib.request
import ssl
from pathlib import Path

PLATFORM_ALIASES = {
    "stripchat.com": "xhamsterlive",
    "xhamsterlive.com": "xhamsterlive",
    "chaturbate.com": "chaturbate",
}
HOST_KEYS = (
    "platformHosts", "webSocketHosts", "hlsMasterHost", "hlsHosts",
    "webHost", "previewHost", "thumbHost",
)
QUALITY_VALUES = {
    "highest", "160p", "240p", "360p", "480p", "540p", "720p", "720p60",
    "960p", "1080p", "1080p60", "2560p60",
}
SIZE_UNITS = [
    ("Ti", 1 << 40), ("Gi", 1 << 30), ("Mi", 1 << 20), ("Ki", 1 << 10), ("Bi", 1),
    ("T", 1_000_000_000_000), ("G", 1_000_000_000), ("M", 1_000_000),
    ("K", 1_000), ("B", 1),
]


def parse_size(text: str) -> int:
    """Match XhRec SizeStrSerializer.parseSizeString (binary prefixes win)."""
    value = text.strip()
    if not value or value == "0":
        return 0
    try:
        return int(value)
    except ValueError:
        pass
    upper = value.upper()
    keys = sorted((k.upper(), v) for k, v in SIZE_UNITS)
    keys.sort(key=lambda kv: -len(kv[0]))
    total = 0
    number = ""
    i = 0
    while i < len(upper):
        c = upper[i]
        if c.isdigit() or c == ".":
            number += c
            i += 1
        elif c.isspace():
            i += 1
        elif c.isalpha():
            match = next((kv for kv in keys if upper.startswith(kv[0], i)), None)
            if not match:
                raise ValueError(f"unknown size unit in {text!r}")
            if not number:
                raise ValueError(f"missing number in {text!r}")
            total += int(float(number) * match[1])
            number = ""
            i += len(match[0])
        else:
            raise ValueError(f"invalid character in size {text!r}")
    if number:
        raise ValueError(f"trailing number in size {text!r}")
    return total


def platform_for(url: str) -> tuple[str | None, str | None]:
    raw = url.strip()
    if "://" not in raw:
        raw = "https://" + raw
    try:
        parsed = urllib.parse.urlparse(raw)
    except ValueError:
        return None, None
    host = (parsed.hostname or "").lower()
    if host.startswith("www."):
        host = host[4:]
    platform = next((p for suffix, p in PLATFORM_ALIASES.items() if host == suffix or host.endswith("." + suffix)), None)
    slug = parsed.path.rstrip("/").rsplit("/", 1)[-1].split("?", 1)[0].split("#", 1)[0]
    return platform, (slug or None)


def parse_list_conf(path: Path, warnings: list[str]) -> list[dict]:
    rooms: list[dict] = []
    if not path.exists():
        warnings.append(f"{path.name} not found; no rooms generated")
        return rooms
    seen: set[tuple[str, str]] = set()
    for lineno, original in enumerate(path.read_text(encoding="utf-8", errors="replace").splitlines(), 1):
        stripped = original.strip()
        if not stripped or stripped.startswith(";"):
            continue
        armed = not stripped.startswith("#")
        body = stripped.lstrip("#").strip() if not armed else stripped
        tokens = body.split()
        if not tokens:
            continue
        platform, name = platform_for(tokens[0])
        if not platform or not name:
            warnings.append(f"list.conf:{lineno}: unsupported URL/channel {tokens[0]!r}; skipped")
            continue
        key = (platform, name.lower())
        if key in seen:
            warnings.append(f"list.conf:{lineno}: duplicate {platform}/{name}; skipped")
            continue
        seen.add(key)
        room = {
            "source": f"list.conf:{lineno}", "platform": platform, "name": name,
            "armed": armed, "quality": "highest", "timeLimitSeconds": 0,
            "sizeLimitBytes": 0, "sourceOptions": {}, "accessPolicy": {},
        }
        if platform == "xhamsterlive":
            policy = {
                "recordPublic": True, "recordFreeSpy": True,
                "autoPayTicket": False, "autoPayGroup": False, "autoPaySpy": False,
            }
        elif platform == "chaturbate":
            policy = {"recordPublic": True}
        else:
            policy = {}
        for token in tokens[1:]:
            if token.startswith("q:"):
                room["quality"] = token[2:] or "highest"
                if room["quality"] not in QUALITY_VALUES:
                    warnings.append(f"list.conf:{lineno}: unknown quality {room['quality']!r}; passed through for review")
            elif token.startswith("limit:"):
                try:
                    seconds = int(token[6:])
                    if seconds < 0:
                        raise ValueError
                    room["timeLimitSeconds"] = seconds
                except ValueError:
                    warnings.append(f"list.conf:{lineno}: invalid limit token {token!r}; ignored")
            elif token.startswith("size:"):
                try:
                    room["sizeLimitBytes"] = parse_size(token[5:])
                except ValueError as exc:
                    warnings.append(f"list.conf:{lineno}: {exc}; ignored")
            elif token.startswith("pkey:"):
                if platform == "xhamsterlive":
                    room["sourceOptions"]["pkey"] = token[5:]
                else:
                    warnings.append(f"list.conf:{lineno}: pkey only applies to xhamsterlive; ignored")
            elif token == "nopublic":
                policy["recordPublic"] = False
            elif token == "nofreespy":
                if platform == "xhamsterlive":
                    policy["recordFreeSpy"] = False
                else:
                    warnings.append(f"list.conf:{lineno}: nofreespy is xhamsterlive-specific; ignored")
            elif token == "autopay":
                if platform == "xhamsterlive":
                    policy["autoPayTicket"] = True
                    policy["autoPaySpy"] = True
                else:
                    warnings.append(f"list.conf:{lineno}: autopay is not ported to {platform}; review paid settings")
            elif token == "autopay:ticket":
                if platform == "xhamsterlive":
                    policy["autoPayTicket"] = True
                else:
                    warnings.append(f"list.conf:{lineno}: autopay:ticket ignored for {platform}")
            elif token == "autopay:private":
                if platform == "xhamsterlive":
                    policy["autoPaySpy"] = True
                else:
                    warnings.append(f"list.conf:{lineno}: autopay:private ignored for {platform}")
            elif token == "autopay:group":
                if platform == "xhamsterlive":
                    policy["autoPayGroup"] = True
                else:
                    warnings.append(f"list.conf:{lineno}: autopay:group ignored for {platform}")
            elif token.startswith("maxticket:") or token.startswith("maxgroup:"):
                field, raw = token.split(":", 1)
                if platform == "xhamsterlive":
                    try:
                        number = int(raw)
                        if number < 0:
                            raise ValueError
                        policy["maxTicketRate" if field == "maxticket" else "maxGroupRate"] = number
                    except ValueError:
                        warnings.append(f"list.conf:{lineno}: invalid {token!r}; ignored")
                else:
                    warnings.append(f"list.conf:{lineno}: {field} is xhamsterlive-specific; ignored")
            else:
                warnings.append(f"list.conf:{lineno}: unknown token {token!r}; ignored (review manually)")
        room["accessPolicy"] = policy
        rooms.append(room)
    return rooms


def read_accounts(path: Path, warnings: list[str]) -> list[dict]:
    accounts: list[dict] = []
    if not path.exists():
        return accounts
    for lineno, original in enumerate(path.read_text(encoding="utf-8", errors="replace").splitlines(), 1):
        line = original.strip()
        if not line or line.startswith("#") or line.startswith(";"):
            continue
        number = len(accounts) + 1
        accounts.append({
            "id": f"v1-account-{number}",
            "userId": 0,
            "username": f"v1-account-{number}",
            "cookie": line,
            "coins": 0,
            # v1 picked any funded account automatically; v2's explicit default list is
            # the closest safe equivalent. Review the selected defaults before enabling paid shows.
            "default": True,
        })
        warnings.append(
            f"users.txt:{lineno}: cookie stored as xhamsterlive account 'v1-account-{number}' with placeholder "
            "username/userId; verify with GET /users (never share the generated file)."
        )
    return accounts


def build_outputs(v1_dir: Path) -> tuple[dict, dict[str, object], dict[str, str], list[str]]:
    warnings: list[str] = []
    rooms = parse_list_conf(v1_dir / "list.conf", warnings)
    xhrec: dict = {}
    xh_path = v1_dir / "xhrec.json"
    if xh_path.exists():
        try:
            loaded = json.loads(xh_path.read_text(encoding="utf-8"))
            if isinstance(loaded, dict):
                xhrec = loaded
            else:
                warnings.append("xhrec.json is not a JSON object; ignored")
        except Exception as exc:
            warnings.append(f"xhrec.json could not be parsed ({exc}); ignored")

    accounts = read_accounts(v1_dir / "users.txt", warnings)
    xh_config: dict = {}
    for key in HOST_KEYS:
        if key in xhrec and xhrec[key] not in (None, "", []):
            xh_config[key] = xhrec[key]
    if "streamAuthKey" in xhrec and isinstance(xhrec["streamAuthKey"], str) and xhrec["streamAuthKey"]:
        xh_config["streamAuthKey"] = xhrec["streamAuthKey"]
    if isinstance(xhrec.get("decryptKeys"), dict):
        keys = {str(k): str(v) for k, v in xhrec["decryptKeys"].items() if isinstance(v, str)}
        if keys:
            xh_config["decryptKeys"] = keys
    if accounts:
        xh_config["accounts"] = accounts
    if xh_config:
        xh_config["_comment"] = "Generated by migrate-v1-to-v2.py; verify accounts/hosts; keep permissions 0600."
        # XHamsterLiveConfig ignores unknown keys; remove the comment marker to keep config clean.
        del xh_config["_comment"]

    log_level = str(xhrec.get("logLevel") or "").strip().upper()
    if log_level not in ("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "OFF"):
        if log_level:
            warnings.append(f"Unknown logLevel {log_level!r}; not applied")
        log_level = ""
    mask = xhrec.get("maskSensitiveLogs") if isinstance(xhrec.get("maskSensitiveLogs"), bool) else None
    plan = {
        "version": 1,
        "note": "Review this file; rooms are applied through the running XhRec 2.x API, not copied into rooms.json.",
        "rooms": rooms,
        "settings": {"logLevel": log_level or None, "mask": mask},
    }
    env: dict[str, str] = {}
    api_token = xhrec.get("apiToken")
    if isinstance(api_token, str) and api_token:
        env["XHREC_API_TOKEN"] = api_token
        warnings.append("apiToken from xhrec.json was written to v2.env; set it in the 2.x environment and keep the file private.")
    return plan, xh_config, env, warnings


def write_new(path: Path, text: str, mode: int = 0o600) -> None:
    path.write_text(text, encoding="utf-8")
    try:
        os.chmod(path, mode)
    except OSError:
        pass


def read_private_text(path: Path) -> str:
    return path.read_text(encoding="utf-8")


class Api:
    def __init__(self, base: str, token: str, insecure: bool):
        self.base = base.rstrip("/")
        self.token = token
        self.ctx = ssl._create_unverified_context() if insecure else None

    def url(self, path: str, params: dict | None = None) -> str:
        query = dict(params or {})
        if self.token:
            query["token"] = self.token
        return self.base + path + (("?" + urllib.parse.urlencode(query)) if query else "")

    def call(self, path: str, params: dict | None = None, form: dict | None = None) -> str:
        data = urllib.parse.urlencode(form).encode() if form is not None else None
        req = urllib.request.Request(self.url(path, params), data=data)
        try:
            with urllib.request.urlopen(req, timeout=45, context=self.ctx) as res:
                return res.read().decode("utf-8", "replace").strip()
        except urllib.error.HTTPError as exc:
            body = exc.read().decode("utf-8", "replace").strip()
            raise RuntimeError(f"HTTP {exc.code}: {body[:500]}") from None


def apply_plan(api: Api, plan: dict, warnings: list[str]) -> list[str]:
    failures: list[str] = []
    for room in plan["rooms"]:
        params = {
            "name": room["name"], "platform": room["platform"],
            "active": "true" if room["armed"] else "false", "quality": room["quality"],
        }
        if room["timeLimitSeconds"] > 0:
            params["limit"] = str(room["timeLimitSeconds"])
        if room["sizeLimitBytes"] > 0:
            params["size"] = str(room["sizeLimitBytes"])
        pkey = room["sourceOptions"].get("pkey")
        if pkey:
            params["pkey"] = pkey
        policy = room["accessPolicy"]
        for key in ("autoPayTicket", "autoPaySpy", "autoPayGroup"):
            if policy.get(key):
                params[key] = "true"
        for key in ("maxTicketRate", "maxGroupRate"):
            if policy.get(key, 0) > 0:
                params[key] = str(policy[key])
        label = f"{room['platform']}/{room['name']} ({room['source']})"
        try:
            room_id = api.call("/api/v2/add", params)
            for kind, key in (("public", "recordPublic"), ("freespy", "recordFreeSpy")):
                if policy.get(key) is False:
                    api.call("/api/v2/filter", {"id": room_id, "kind": kind, "v": "false"})
            print(f"OK   {label} -> roomId={room_id} armed={room['armed']}")
        except Exception as exc:
            failures.append(label)
            print(f"FAIL {label}: {exc}", file=sys.stderr)
    settings = plan.get("settings") or {}
    if settings.get("logLevel"):
        try:
            api.call("/log/level", form={"level": settings["logLevel"]})
            print(f"OK   logLevel={settings['logLevel']}")
        except Exception as exc:
            failures.append("logLevel")
            print(f"FAIL logLevel: {exc}", file=sys.stderr)
    if settings.get("mask") is not None:
        try:
            current = api.call("/mask/status").lower() == "true"
            if current != settings["mask"]:
                api.call("/mask/toggle")
            print(f"OK   mask={settings['mask']}")
        except Exception as exc:
            failures.append("mask")
            print(f"FAIL mask: {exc}", file=sys.stderr)
    return failures


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Migrate XhRec 1.x configuration to 2.0 safely")
    parser.add_argument("--v1-dir", default=".", help="directory containing v1 list.conf / users.txt / xhrec.json")
    parser.add_argument("--out", default="xhrec-v2-migration", help="new output directory for generated 2.x files")
    parser.add_argument("--force", action="store_true", help="overwrite generated files in --out (never touches v1 files)")
    parser.add_argument("--apply", action="store_true", help="after writing files, create rooms through a running XhRec 2.x server")
    parser.add_argument("--server", default="https://localhost:8090", help="XhRec 2.x base URL for --apply")
    parser.add_argument("--token", default=os.environ.get("XHREC_API_TOKEN", ""), help="2.x API token (or XHREC_API_TOKEN env)")
    parser.add_argument("--insecure", action="store_true", help="skip TLS certificate verification for --apply (self-signed local server)")
    args = parser.parse_args(argv)

    v1 = Path(args.v1_dir)
    if not v1.is_dir():
        parser.error(f"--v1-dir is not a directory: {v1}")
    out = Path(args.out)
    plan, xh_config, env, warnings = build_outputs(v1)
    targets = [out / "migration-plan.json", out / "MIGRATION-README.txt"]
    if xh_config:
        targets.append(out / "xhamsterlive.json")
    if env:
        targets.append(out / "v2.env")
    if out.exists() and not out.is_dir():
        parser.error(f"--out is not a directory: {out}")
    if out.exists():
        existing = [p for p in targets if p.exists()]
        if existing and not args.force:
            parser.error("refusing to overwrite existing files (use --force after inspection): " + ", ".join(str(p) for p in existing))
    out.mkdir(parents=True, exist_ok=True)

    write_new(out / "migration-plan.json", json.dumps(plan, ensure_ascii=False, indent=2) + "\n")
    if xh_config:
        write_new(out / "xhamsterlive.json", json.dumps(xh_config, ensure_ascii=False, indent=2) + "\n")
    if env:
        write_new(out / "v2.env", "".join(f"{k}={shlex.quote(v)}\n" for k, v in env.items()))
    readme = """XhRec 1.x -> 2.0 migration helper output
==========================================

Inputs are only read, never modified or deleted.  No file here is a live rooms.json:
2.x needs platform channel ids, which are resolved by the running server.

Generated files (review before copying into the 2.x config directory):
  migration-plan.json  parsed rooms/settings; may contain pkey/source details (0600)
  xhamsterlive.json    hosts/keys + accounts derived from xhrec.json/users.txt (0600)
  v2.env               recommended XHREC_API_TOKEN value, if the old xhrec.json had one (0600)

Steps:
  1. Stop XhRec 1.x and keep a backup of its directory.
  2. Start XhRec 2.x with a new/empty config directory and point
     XHREC_XHLIVE_CONFIG at the generated xhamsterlive.json (and XHREC_API_TOKEN
     from v2.env if present).  Do not run 1.x and 2.x against the same config/account.
  3. Apply rooms through the running 2.x server (resolves platform channel ids):
       python3 migrate-v1-to-v2.py --v1-dir <old-dir> --out <this-dir> --force \\
         --apply --insecure --server https://localhost:8090
     Add --token <token> if the server requires one; the script also reads XHREC_API_TOKEN.
  4. Verify with GET /platforms, /api/v2/list, /api/v2/status and /spend, and review
     every warning printed below.  Paid flags, budgets and user cookies need a manual
     review; v1 spend/ledger history is never imported automatically.

Warnings:
""" + ("\n".join("  - " + w for w in warnings) if warnings else "  - none") + "\n"
    write_new(out / "MIGRATION-README.txt", readme, 0o600)
    print(f"wrote {len(plan['rooms'])} planned room(s) to {out}")
    for warning in warnings:
        print(f"warning: {warning}", file=sys.stderr)
    if not args.apply:
        print("dry-run only: inspect output, then re-run with --apply to create rooms through the 2.x API")
        return 0
    api = Api(args.server, args.token, args.insecure)
    failures = apply_plan(api, plan, warnings)
    if failures:
        print(f"{len(failures)} item(s) failed: {', '.join(failures)}", file=sys.stderr)
        return 1
    print("migration apply complete; verify with /api/v2/list and /api/v2/status")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
