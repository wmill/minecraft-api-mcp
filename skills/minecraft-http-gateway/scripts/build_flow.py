#!/usr/bin/env python3
import argparse
import json
import os
import sys
import urllib.error
import urllib.request


DEFAULT_BASE_URL = "http://localhost:7070"
LOCK_HEADER = "X-Area-Lock-Id"


def request(method: str, url: str, payload: dict | None = None, lock_id: str | None = None) -> tuple[bytes, str]:
    body = None if payload is None else json.dumps(payload).encode("utf-8")
    headers = {"Accept": "application/json"}
    if lock_id:
        headers[LOCK_HEADER] = lock_id
    if body is not None:
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=body, headers=headers, method=method)
    with urllib.request.urlopen(req) as response:
        return response.read(), response.headers.get_content_type()


def request_json(method: str, url: str, payload: dict | None = None, lock_id: str | None = None) -> object:
    raw, content_type = request(method, url, payload, lock_id)
    if not raw:
        return {}
    if content_type != "application/json":
        raise ValueError(f"Expected JSON response, got {content_type}")
    return json.loads(raw.decode("utf-8"))


def print_json(value: object) -> None:
    print(json.dumps(value, indent=2, sort_keys=True))


def maybe_world(target: dict, world: str | None) -> None:
    if world:
        target["world"] = world


def add_world(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--world", help="World name, defaults to minecraft:overworld")


def add_lock(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--lock-id", default=os.environ.get("MINECRAFT_AREA_LOCK_ID"),
                        help="Area lock token (X-Area-Lock-Id); defaults to MINECRAFT_AREA_LOCK_ID")


def main() -> int:
    parser = argparse.ArgumentParser(description="Inspect, undo and redo recorded builds over HTTP.")
    parser.add_argument("--base-url", default=os.environ.get("MINECRAFT_API_BASE_URL", DEFAULT_BASE_URL))
    subparsers = parser.add_subparsers(dest="command", required=True)

    status = subparsers.add_parser("status", help="Show a recorded build and its tasks")
    status.add_argument("--build-id", required=True)

    for name in ("undo", "redo"):
        p = subparsers.add_parser(name, help=f"{name.capitalize()} a recorded NBT placement from its snapshot")
        p.add_argument("--build-id", required=True)
        p.add_argument("--force", action="store_true", help="Restore even if later builds overlap (erases them)")
        add_lock(p)

    query = subparsers.add_parser("query-location")
    for field in ("min-x", "min-y", "min-z", "max-x", "max-y", "max-z"):
        query.add_argument(f"--{field}", type=int, required=True)
    add_world(query)
    query.add_argument("--include-in-progress", action="store_true")

    args = parser.parse_args()
    base_url = args.base_url.rstrip("/")

    try:
        if args.command == "status":
            result = request_json("GET", f"{base_url}/api/builds/{args.build_id}")
        elif args.command in ("undo", "redo"):
            payload = {"force": True} if args.force else {}
            result = request_json("POST", f"{base_url}/api/builds/{args.build_id}/{args.command}", payload, args.lock_id)
        elif args.command == "query-location":
            payload = {
                "min_x": args.min_x, "min_y": args.min_y, "min_z": args.min_z,
                "max_x": args.max_x, "max_y": args.max_y, "max_z": args.max_z,
                "include_in_progress": args.include_in_progress,
            }
            maybe_world(payload, args.world)
            result = request_json("POST", f"{base_url}/api/builds/query-location", payload)
        else:
            parser.error(f"unknown command: {args.command}")

        print_json(result)
        return 0
    except urllib.error.HTTPError as exc:
        body = exc.read().decode("utf-8", errors="replace")
        print(f"HTTP {exc.code}: {body}", file=sys.stderr)
        return 1
    except urllib.error.URLError as exc:
        print(f"Request failed: {exc}", file=sys.stderr)
        return 1
    except (json.JSONDecodeError, ValueError) as exc:
        print(f"Invalid input or response: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
