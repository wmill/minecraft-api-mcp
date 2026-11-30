from __future__ import annotations

import pytest
from fastapi.testclient import TestClient

from conftest import SIMPLE_SOURCE, make_config
from starlark_service.app import create_app


def build(config, body):
    return TestClient(create_app(config)).post("/build", json=body)


def test_runaway_script_is_killed_by_timeout(tmp_path):
    config = make_config(tmp_path / "cache", build_timeout_s=1.0)
    source = (
        "def build():\n"
        "    total = 0\n"
        "    for i in range(1000000000):\n"
        "        total += i\n"
        "    return None\n"
    )
    result = build(config, {"source": source, "root_size": [1, 1, 1]}).json()
    assert result["ok"] is False
    assert result["error_kind"] == "timeout"
    assert "time limit" in result["diagnostics"][0]["message"]
    assert result["hint"]


def test_root_volume_cap_is_enforced(tmp_path):
    config = make_config(tmp_path / "cache", max_root_volume=10)
    result = build(config, {"source": SIMPLE_SOURCE, "root_size": [3, 3, 3]}).json()
    assert result["ok"] is False
    assert result["error_kind"] == "resource_limit"
    assert "root volume" in result["diagnostics"][0]["message"]


def test_nbt_byte_cap_is_enforced(tmp_path):
    config = make_config(tmp_path / "cache", max_nbt_bytes=10)
    result = build(config, {"source": SIMPLE_SOURCE, "root_size": [1, 1, 1]}).json()
    assert result["ok"] is False
    assert result["error_kind"] == "resource_limit"
    assert "exceeding the maximum" in result["diagnostics"][0]["message"]


def test_full_queue_returns_429(tmp_path):
    config = make_config(tmp_path / "cache", max_concurrent_builds=0)
    response = build(config, {"source": SIMPLE_SOURCE, "root_size": [1, 1, 1]})
    assert response.status_code == 429


def test_failed_builds_leave_no_artifacts(tmp_path):
    cache_dir = tmp_path / "cache"
    config = make_config(cache_dir, max_nbt_bytes=10)
    build(config, {"source": SIMPLE_SOURCE, "root_size": [1, 1, 1]})
    assert not list(cache_dir.glob("*/slk_*"))
    assert not list(cache_dir.glob("*/*.tmp"))


@pytest.mark.parametrize("body,code", [
    ({"props": {"nested": [True, {"n": 2**63}]}}, "invalid_props"),
    ({"props": {"nested": {"n": -(2**63)-1}}}, "invalid_props"),
    ({"root_size": [2**31, 1, 1]}, "invalid_root_size"),
    ({"root_size": [1, 2**31, 1]}, "invalid_root_size"),
])
def test_integer_errors_are_structured(tmp_path, body, code):
    config = make_config(tmp_path / "cache")
    result = build(config, {"source": SIMPLE_SOURCE, **body}).json()
    assert result["error_kind"] == "build_error"
    assert result["diagnostics"][0]["code"] == code
    assert not list(config.cache_dir.rglob("*.nbt"))


@pytest.mark.parametrize("operation", ["fill_region", "carve_region"])
def test_invalid_geometry_is_rejected_in_bounded_worker(tmp_path, operation):
    config = make_config(tmp_path / "cache", build_timeout_s=5.0)
    block = ', block("minecraft:stone")' if operation == "fill_region" else ""
    source = f'def build(): return component("C", {{}}, {operation}([0,0,0], [2147483647,2147483647,2147483647]{block}), min_size=[1,1,1])'
    result = build(config, {"source": source}).json()
    assert result["error_kind"] == "build_error"
    assert result["diagnostics"][0]["code"] == "root_overflow"
    assert not list(config.cache_dir.rglob("*.nbt"))


def test_volume_limit_precedes_invalid_layout(tmp_path):
    config = make_config(tmp_path / "cache", max_root_volume=10)
    source = 'def build(): return component("C", {}, transform([2147483647,0,0], 0, [1,1,1], group([])), min_size=[3,3,3])'
    result = build(config, {"source": source}).json()
    assert result["error_kind"] == "resource_limit"
    assert not list(config.cache_dir.rglob("*.nbt"))
