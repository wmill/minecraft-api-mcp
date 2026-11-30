"""Linux container smoke check; run against the built service image:

docker run --rm -i --memory=3g --ulimit core=0 IMAGE python - < scripts/verify_starlark_limits.py

Uses a temporary cache only. The image supplies Python and the installed service.
"""
from __future__ import annotations

import asyncio
from dataclasses import replace
from pathlib import Path
import subprocess
import sys
import tempfile

from starlark_service.config import load_config
from starlark_service.sandbox import Sandbox


async def main():
    assert sys.platform == "linux", "run inside the service image"
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        config = replace(load_config(), cache_dir=root, build_timeout_s=5)
        normal = 'def build(): return component("C", {}, place_block([0,0,0], block("minecraft:stone")), min_size=[1,1,1])'

        async def check(name, source, expected=None, **overrides):
            output = root / f"{name}.nbt"
            result = await Sandbox(replace(config, **overrides)).build(source, "build", {}, None, output)
            if expected is None:
                assert result["ok"], result
                assert result["block_count"] == 1 and result["entity_count"] == 0
                assert result["palette"] == [{"block": "minecraft:stone", "count": 1}]
                assert output.is_file()
            else:
                assert result["error_kind"] == expected, result
                assert not output.exists() and not Path(f"{output}.stages").exists()
            print(f"{name}: passed", flush=True)

        await check("normal", normal)
        await check("early-limit", normal.replace("[1,1,1]", "[2147483647,2147483647,2147483647]"), "resource_limit")
        for operation in ("fill_region", "carve_region"):
            block = ', block("minecraft:stone")' if operation == "fill_region" else ""
            source = f'def build(): return component("C", {{}}, {operation}([0,0,0], [2147483647,2147483647,2147483647]{block}), min_size=[1,1,1])'
            await check(operation, source, "build_error")
        runaway = "def build():\n    total = 0\n    for i in range(1000000000):\n        total += i\n    return None"
        await check("timeout-cleanup", runaway, "timeout", build_timeout_s=0.5)
        # Bounded container and worker caps make this allocation probe safe.
        allocation = "def build():\n    values = [0] * 100000000\n    return values"
        await check("memory-crash-cleanup", allocation, "crash", build_memory_mb=128)
        # Independently prove RLIMIT_DATA rejects allocation, rather than only
        # relying on a runtime startup failure under the low cap.
        probe = subprocess.run([sys.executable, "-c", "\n".join([
            "from starlark_service.runner import _apply_memory_limit",
            "_apply_memory_limit(128)",
            "try: bytearray(256 * 1024 * 1024)",
            "except MemoryError: raise SystemExit(0)",
            "raise SystemExit('memory limit did not reject allocation')",
        ])], timeout=5, capture_output=True, text=True)
        assert probe.returncode == 0, probe.stderr
        print("memory-allocation-limit: passed", flush=True)


if __name__ == "__main__":
    asyncio.run(main())
