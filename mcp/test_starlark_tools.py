"""Registration and configuration tests for the Starlark build service tools."""

from minecraft_mcp.config import STARLARK_SERVICE_URL
from minecraft_mcp.tools.registry import get_handler
from minecraft_mcp.tools.schemas import TOOL_SCHEMAS

from copy import deepcopy
from unittest.mock import AsyncMock

import httpx
import jsonschema
import pytest

from minecraft_mcp.handlers import starlark
from minecraft_mcp.utils.starlark_diagnostics import compact_diagnostics
from minecraft_mcp.utils.starlark_models import StarlarkResult

BUILT = {
    "ok": True, "artifact_id": "slk_0123456789abcdef", "size": [7, 5, 9],
    "block_count": 100, "entity_count": 1, "ground_level": 1, "y_offset": -1,
    "build_ms": 12, "cached": False, "nbt_bytes": 123, "palette": [],
}


@pytest.fixture
def clients(monkeypatch):
    service = AsyncMock()
    service.build.return_value = deepcopy(BUILT)
    service.get_artifact.return_value = deepcopy(BUILT)
    service.get_artifact_nbt.return_value = b"nbt"
    api = AsyncMock()
    api.place_nbt_structure_bytes.return_value = {"success": True, "build_id": "recorded"}
    monkeypatch.setattr(starlark, "_starlark_client", lambda: service)
    return api, service


def checked(result):
    data = result.structuredContent
    jsonschema.validate(data, StarlarkResult.model_json_schema())
    assert result.isError == (not data["ok"])
    return data


def status_error(status, detail):
    request = httpx.Request("POST", "http://service/build")
    return httpx.HTTPStatusError("rejected", request=request,
                                 response=httpx.Response(status, json={"detail": detail}, request=request))


@pytest.mark.parametrize("cached", [False, True])
async def test_compile_only_never_places(clients, cached):
    api, service = clients
    service.build.return_value["cached"] = cached
    data = checked(await starlark.handle_build_starlark_structure(api, "source"))
    assert data["cached"] is cached
    assert data["compilation_ok"] is True
    assert data["artifact_id"] == BUILT["artifact_id"]
    api.place_nbt_structure_bytes.assert_not_called()
    service.get_artifact_nbt.assert_not_called()


@pytest.mark.parametrize("cached", [False, True])
@pytest.mark.parametrize("offset", [False, True])
async def test_combined_placement_reuses_metadata_and_applies_offset_once(clients, cached, offset):
    api, service = clients
    service.build.return_value["cached"] = cached
    data = checked(await starlark.handle_build_starlark_structure(
        api, "source", placement={"x": 10, "y": 64, "z": 20, "apply_y_offset": offset}))
    assert data["placement"]["position"] == {"x": 10, "y": 63 if offset else 64, "z": 20}
    assert data["placement"]["requested_position"]["y"] == 64
    assert data["placement"]["build_id"] == "recorded"
    assert data["compilation_ok"] is True
    service.get_artifact.assert_not_called()
    service.build.assert_awaited_once_with("source", entry="build", props=None, root_size=None)
    api.place_nbt_structure_bytes.assert_awaited_once_with(
        b"nbt", BUILT["artifact_id"] + ".nbt", 10, 63 if offset else 64, 20,
        "minecraft:overworld", "NONE", True, True, False,
        provenance={"kind": "starlark", "artifact_id": BUILT["artifact_id"], "entry": "build", "props": {},
                    "y_offset": -1 if offset else 0, "target": {"x": 10, "y": 64, "z": 20}, "source": "source",
                    "details": {"apply_y_offset": offset, "library_loads": []}})
    # The script was in hand, so it was not refetched from the service.
    service.get_artifact_source.assert_not_called()


async def test_standalone_placement_reuses_artifact(clients):
    api, service = clients
    data = checked(await starlark.handle_place_starlark_structure(
        api, BUILT["artifact_id"], 1, 65, 2, world="minecraft:the_nether",
        rotation="CLOCKWISE_90", include_entities=False))
    assert data["placement"]["position"]["y"] == 64
    assert data["placement"]["world"] == "minecraft:the_nether"
    service.build.assert_not_called()
    assert api.place_nbt_structure_bytes.call_args.args[7] is False  # include_entities


async def test_build_failure_groups_diagnostics_and_never_places(clients):
    api, service = clients
    service.build.return_value = {"ok": False, "error_kind": "build_error", "diagnostics": [
        {"code": "block_conflict", "message": "collision", "component_path": "Wall",
         "coordinates": [x, 0, z], "details": {"existingComponent": "Floor"}}
        for x in range(20) for z in range(20)
    ]}
    result = await starlark.handle_build_starlark_structure(api, "source", placement={"x": 0, "y": 64, "z": 0})
    data = checked(result)
    assert data["diagnostic_count"] == 400
    assert len(data["diagnostics"]) == 1
    group = data["diagnostics"][0]
    assert group["count"] == 400
    assert len(group["coordinate_samples"]) == 3
    assert group["details"]["existingComponent"] == "Floor"
    assert "Fixtures" in group["hint"]
    assert len(result.content[0].text) < 1500
    api.place_nbt_structure_bytes.assert_not_called()


def test_distinct_groups_preserve_regions_and_report_omissions():
    result = compact_diagnostics({"diagnostics": [
        {"code": "root_overflow", "message": "outside", "component_path": str(i),
         "region": {"min": [0, 0, 0], "max": [1, 1, 1]}, "coordinates": [2, 0, 0]}
        for i in range(7)
    ]})
    assert result["diagnostic_count"] == 7
    assert result["omitted_group_count"] == 2
    assert [g["component_path"] for g in result["diagnostics"]] == [str(i) for i in range(5)]
    assert result["diagnostics"][0]["region"]["max"] == [1, 1, 1]
    assert "bounds" in result["diagnostics"][0]["hint"]


@pytest.mark.parametrize("status,kind", [(400, "invalid_request"), (422, "invalid_request"), (429, "busy"), (503, "unavailable")])
async def test_service_errors_are_classified(clients, status, kind):
    api, service = clients
    service.build.side_effect = status_error(status, [{"loc": ["body", "root_size", 1], "msg": "expected integer"}])
    result = await starlark.handle_build_starlark_structure(api, "source")
    assert checked(result)["error_kind"] == kind
    if status in (400, 422):
        assert "body.root_size.1" in result.content[0].text


@pytest.mark.parametrize("exception,status", [
    (httpx.ReadTimeout("lost response"), "unknown"),
    (status_error(500, "server failure"), "unknown"),
    (status_error(400, "unknown world"), "failed"),
])
async def test_placement_errors_keep_compilation_and_do_not_retry(clients, exception, status):
    api, service = clients
    api.place_nbt_structure_bytes.side_effect = exception
    data = checked(await starlark.handle_build_starlark_structure(api, "source", placement={"x": 0, "y": 64, "z": 0}))
    assert data["compilation_ok"] is True
    assert data["artifact_id"] == BUILT["artifact_id"]
    assert data["size"] == BUILT["size"]
    assert data["placement"]["status"] == status
    api.place_nbt_structure_bytes.assert_awaited_once()


async def test_backend_reports_placement_failure(clients):
    api, service = clients
    api.place_nbt_structure_bytes.return_value = {"success": False, "error": "failed"}
    data = checked(await starlark.handle_build_starlark_structure(api, "source", placement={"x": 0, "y": 64, "z": 0}))
    assert data["placement"]["status"] == "failed"
    assert "partial" in data["hint"]


async def test_evicted_artifact_is_an_error(clients):
    api, service = clients
    service.get_artifact.side_effect = status_error(404, "missing")
    data = checked(await starlark.handle_place_starlark_structure(api, BUILT["artifact_id"], 1, 64, 2))
    assert data["error_kind"] == "not_found"
    assert "Recompile" in data["hint"]
    api.place_nbt_structure_bytes.assert_not_called()


@pytest.mark.parametrize("placement", [{"x": 0}, {"x": True, "y": 64, "z": 0}, {"x": 0, "y": 64, "z": 0, "rotation": "90"}])
async def test_invalid_placement_rejected_before_compilation(clients, placement):
    api, service = clients
    data = checked(await starlark.handle_build_starlark_structure(api, "source", placement=placement))
    assert data["error_kind"] == "invalid_request"
    service.build.assert_not_called()


async def test_docs_default_to_quickstart_and_support_component(clients):
    api, service = clients
    service.get_catalog.return_value = "docs"
    await starlark.handle_get_starlark_docs(api)
    service.get_catalog.assert_awaited_with("quickstart", None)
    await starlark.handle_get_starlark_docs(api, component="Bench")
    service.get_catalog.assert_awaited_with("quickstart", "Bench")
    for topic in ("index", "math"):
        await starlark.handle_get_starlark_docs(api, topic=topic)
        service.get_catalog.assert_awaited_with(topic, None)
    await starlark.handle_get_starlark_docs(api, topic="unknown", component="HipRoof")
    service.get_catalog.assert_awaited_with("unknown", "HipRoof")


async def test_unknown_docs_return_short_error(clients):
    api, service = clients
    service.get_catalog.side_effect = status_error(400, "Unknown component. Valid components: HipRoof")
    result = await starlark.handle_get_starlark_docs(api, component="missing")
    assert result.isError
    assert "Unknown component" in result.content[0].text
    assert len(result.content[0].text) < 500


async def test_client_requests_match_http_contract(monkeypatch):
    from minecraft_mcp.client.starlark_service import StarlarkServiceClient
    from minecraft_mcp.client.minecraft_api import MinecraftAPIClient
    import json

    requests = []
    def respond(request):
        requests.append(request)
        if request.url.path == "/build":
            return httpx.Response(200, json=BUILT)
        if request.url.path.endswith("/place"):
            return httpx.Response(200, json={"success": True})
        return httpx.Response(200, text="docs")

    real_client = httpx.AsyncClient
    monkeypatch.setattr(httpx, "AsyncClient", lambda **kwargs: real_client(
        transport=httpx.MockTransport(respond), **kwargs))
    service = StarlarkServiceClient("http://starlark")
    await service.build("source", entry="custom", props={"width": 3}, root_size=[3, 4, 5])
    assert json.loads(requests[-1].content) == {
        "source": "source", "entry": "custom", "props": {"width": 3}, "root_size": [3, 4, 5]}
    await service.get_catalog()
    assert dict(requests[-1].url.params) == {"topic": "quickstart"}
    await service.get_catalog(component="Bench")
    assert dict(requests[-1].url.params) == {"component": "Bench"}
    await service.get_artifact_image("slk_0123456789abcdef", "top", 128)
    assert requests[-1].url.path == "/artifacts/slk_0123456789abcdef/images/top"
    assert dict(requests[-1].url.params) == {"max_px": "128"}
    await service.get_artifact_image("slk_0123456789abcdef")
    assert requests[-1].url.path.endswith("/images/sheet")
    assert not requests[-1].url.params
    await MinecraftAPIClient("http://minecraft").place_nbt_structure_bytes(
        b"nbt", "build.nbt", 1, 63, 2, rotation="CLOCKWISE_90", include_entities=False)
    request = requests[-1]
    assert request.url.path == "/api/world/structure/place"
    assert request.extensions["timeout"]["read"] == 40.0
    assert b'filename="build.nbt"' in request.content
    assert b"CLOCKWISE_90" in request.content
    assert b"false" in request.content


async def test_download_failure_never_uploads_and_preserves_compilation(clients):
    api, service = clients
    service.get_artifact_nbt.side_effect = status_error(404, "evicted")
    data = checked(await starlark.handle_build_starlark_structure(
        api, "source", placement={"x": 1, "y": 64, "z": 2}))
    assert data["compilation_ok"] is True
    assert data["artifact_id"] == BUILT["artifact_id"]
    assert data["placement"]["status"] == "failed"
    api.place_nbt_structure_bytes.assert_not_called()

STARLARK_TOOLS = [
    "build_starlark_structure",
    "place_starlark_structure",
    "get_starlark_docs",
    "list_starlark_examples",
    "get_starlark_example",
    "save_starlark_script",
    "search_starlark_library",
    "get_starlark_script",
    "deprecate_starlark_script",
    "get_starlark_preview",
]


def test_starlark_tools_are_registered():
    names = {tool.name for tool in TOOL_SCHEMAS}
    for tool_name in STARLARK_TOOLS:
        assert tool_name in names
        assert get_handler(tool_name) is not None


def test_starlark_service_url_has_local_default():
    assert STARLARK_SERVICE_URL == "http://localhost:7090"


SAVED = {"ok": True, "created": True, "name": "pillar", "version": 2, "load_path": "../library/pillar/v2.star",
         "artifact_id": "slk_0123456789abcdef", "exports": ["Pillar"], "params": [{"name": "height", "default": 3}],
         "signatures": {"Pillar": "Pillar(height=2)"}, "size": [1, 3, 1]}

META = {
    "name": "pillar", "title": "Stone pillar", "description": "A column", "tags": ["structural"], "latest": 2,
    "versions": [
        {"version": v, "author": "agent-a", "notes": None, "parent": None, "entry": "build", "props": {},
         "params": [{"name": "height", "default": 3}], "exports": ["Pillar"], "size": [1, 3, 1],
         "signatures": {"Pillar": "Pillar(height=2)"}, "loads": ["library/base/v3.star:Plinth", "lib/roofs.star:HipRoof"],
         "block_count": 3, "ground_level": 0}
        for v in (1, 2)
    ],
    "used_by": [{"name": "pillar_pair", "version": 1, "loads_version": 1}],
}


async def test_save_reports_load_line_and_omits_unset_fields(clients):
    api, service = clients
    service.save_library.return_value = deepcopy(SAVED)
    result = await starlark.handle_save_starlark_script(api, "pillar", artifact_id="slk_0123456789abcdef",
                                                        tags=["structural"])
    service.save_library.assert_awaited_once_with(
        {"name": "pillar", "artifact_id": "slk_0123456789abcdef", "tags": ["structural"]})
    text = result.content[0].text
    assert "Saved pillar@2." in text
    assert 'load("../library/pillar/v2.star", "Pillar")' in text
    assert "Exports Pillar(height=2)" in text
    assert "demo build() 1x3x1" in text
    assert "height=3" in text


async def test_save_reports_dropped_grid_props(clients):
    api, service = clients
    service.save_library.return_value = {**deepcopy(SAVED), "dropped_props": ["ground"]}
    text = (await starlark.handle_save_starlark_script(api, "pillar", artifact_id="slk_0123456789abcdef")).content[0].text
    assert "Grid props (ground) are site-specific, so they were left out" in text


async def test_save_without_exports_nudges_toward_a_component(clients):
    api, service = clients
    service.save_library.return_value = {**deepcopy(SAVED), "exports": [], "signatures": {}}
    text = (await starlark.handle_save_starlark_script(api, "pillar", source="src")).content[0].text
    assert "No UpperCamel component exported" in text
    assert "Size 1x3x1," in text


async def test_save_build_failure_returns_diagnostics(clients):
    api, service = clients
    service.save_library.return_value = {
        "ok": False, "error_kind": "starlark_error", "hint": "fix it",
        "diagnostics": [{"code": "starlark_error", "message": "boom", "component_path": "<root>"}],
    }
    result = await starlark.handle_save_starlark_script(api, "pillar", source="bad")
    data = checked(result)
    assert data["ok"] is False
    assert result.content[0].text.startswith("Not saved")


async def test_search_formats_results_and_size_filter(clients):
    api, service = clients
    service.search_library.return_value = {"results": [{
        "name": "pillar", "latest": 2, "title": "Stone pillar", "description": "A column", "tags": ["structural"],
        "size": [1, 3, 1], "exports": ["Pillar"], "signatures": {"Pillar": "Pillar(height=2)"},
        "load_path": "../library/pillar/v2.star",
    }]}
    result = await starlark.handle_search_starlark_library(api, query="pillar", max_size=[5, None, 5])
    service.search_library.assert_awaited_once_with(q="pillar", tag=None, author=None, max_x=5, max_y=None,
                                                    max_z=5, limit=10, include_deprecated=None)
    text = result.content[0].text
    assert "pillar@2 — Stone pillar (demo build() 1x3x1; tags structural)" in text
    assert "exports Pillar(height=2) via ../library/pillar/v2.star" in text


async def test_get_script_shows_pinned_version_and_source(clients):
    api, service = clients
    service.get_library_entry.return_value = deepcopy(META)
    service.get_library_source.return_value = (1, "def build():\n    return None\n")
    text = (await starlark.handle_get_starlark_script(api, "pillar", version=1)).content[0].text
    assert "pillar@1 — Stone pillar (latest is v2)" in text
    assert 'load("../library/pillar/v1.star", "Pillar")' in text
    assert 'parent="pillar@1"' in text
    assert "Uses library: base@3 (Plinth)" in text
    assert "Used by: pillar_pair@1 (loads v1)" in text
    assert "def build():" in text


async def test_get_script_not_found(clients):
    api, service = clients
    request = httpx.Request("GET", "http://service/library/missing")
    service.get_library_entry.side_effect = httpx.HTTPStatusError(
        "missing", request=request, response=httpx.Response(404, json={"detail": "library entry 'missing' not found"},
                                                            request=request))
    result = await starlark.handle_get_starlark_script(api, "missing")
    assert result.isError
    assert "not found" in result.content[0].text


PNG = b"\x89PNG\r\n\x1a\nfake"


async def test_preview_returns_image_with_orientation(clients):
    api, service = clients
    service.get_artifact_preview.return_value = (PNG, {"x-artifact-size": "7x9x7"})
    result = await starlark.handle_get_starlark_preview(api, "slk_0123456789abcdef", view="top", max_px=256)
    assert not result.isError
    assert result.content[0].type == "image"
    assert result.content[0].mimeType == "image/png"
    assert "north up" in result.content[1].text
    assert "size 7x9x7" in result.content[1].text
    assert "view='floors'" in result.content[1].text
    service.get_artifact_preview.assert_awaited_once_with("slk_0123456789abcdef", "top", 256, None, True)


async def test_preview_frame_is_described_and_can_be_turned_off(clients):
    api, service = clients
    service.get_artifact_preview.return_value = (PNG, {"x-artifact-size": "7x9x7"})
    framed = await starlark.handle_get_starlark_preview(api, "slk_0123456789abcdef", view="top")
    assert "spot heights" in framed.content[1].text and "local coordinates" in framed.content[1].text
    service.get_artifact_preview.reset_mock()
    bare = await starlark.handle_get_starlark_preview(api, "slk_0123456789abcdef", view="top", annotate=False)
    assert "spot heights" not in bare.content[1].text
    service.get_artifact_preview.assert_awaited_once_with("slk_0123456789abcdef", "top", None, None, False)


async def test_preview_passes_one_cut_and_explains_it(clients):
    api, service = clients
    service.get_artifact_preview.return_value = (PNG, {"x-artifact-size": "7x9x7"})
    result = await starlark.handle_get_starlark_preview(api, "slk_0123456789abcdef", view="iso", cut_y=2)
    assert not result.isError
    assert "iso at cut_y=2" in result.content[1].text
    assert "local coordinates" in result.content[1].text
    service.get_artifact_preview.assert_awaited_once_with("slk_0123456789abcdef", "iso", None, {"cut_y": 2}, True)


async def test_floors_preview_lists_levels(clients):
    api, service = clients
    service.get_artifact_preview.return_value = (PNG, {"x-preview-floors": "0:2,4:6"})
    result = await starlark.handle_get_starlark_preview(api, "slk_0123456789abcdef", view="floors")
    assert "floor y=0 (cut y=2), floor y=4 (cut y=6)" in result.content[1].text


@pytest.mark.parametrize("status, kind", [(404, "not_found"), (503, "preview_unavailable"), (400, "invalid_request")])
async def test_preview_errors_are_classified(clients, status, kind):
    api, service = clients
    service.get_artifact_preview.side_effect = status_error(status, "nope")
    result = await starlark.handle_get_starlark_preview(api, "slk_0123456789abcdef")
    assert result.isError
    assert result.structuredContent["error_kind"] == kind


async def test_build_attaches_thumbnail_only_when_asked(clients):
    api, service = clients
    service.get_artifact_image.return_value = PNG
    plain = await starlark.handle_build_starlark_structure(api, "source")
    assert all(item.type == "text" for item in plain.content)
    service.get_artifact_image.assert_not_called()

    result = await starlark.handle_build_starlark_structure(api, "source", include_preview=True)
    checked(result)
    assert [item.type for item in result.content] == ["text", "image", "text"]
    service.get_artifact_image.assert_awaited_once_with(BUILT["artifact_id"], "iso", starlark.THUMBNAIL_PX)


async def test_thumbnail_failure_never_fails_the_build(clients):
    api, service = clients
    service.get_artifact_image.side_effect = status_error(503, "render timeout")
    result = await starlark.handle_build_starlark_structure(
        api, "source", include_preview=True, placement={"x": 1, "y": 64, "z": 2})
    data = checked(result)
    assert data["ok"] is True
    assert data["placement"]["status"] == "placed"
    assert "Preview unavailable" in result.content[-1].text


async def test_failed_build_never_renders(clients):
    api, service = clients
    service.build.return_value = {"ok": False, "error_kind": "starlark_error", "diagnostics": [
        {"code": "starlark_error", "message": "boom", "component_path": "build"}]}
    result = await starlark.handle_build_starlark_structure(api, "source", include_preview=True)
    assert result.isError
    service.get_artifact_image.assert_not_called()


STAGED = {**BUILT, "stages": [{"stage": 0, "block_count": 90, "nbt_bytes": 80},
                              {"stage": 1, "block_count": 1, "nbt_bytes": 20},
                              {"stage": 4, "block_count": 1, "nbt_bytes": 20}],
          "stage_delay_ticks": 3}


async def test_staged_artifact_sends_every_stage_in_order(clients):
    api, service = clients
    service.get_artifact.return_value = deepcopy(STAGED)
    service.get_artifact_nbt.side_effect = lambda artifact_id, stage=None: b"final" if stage is None else f"s{stage}".encode()
    api.place_nbt_structure_bytes.return_value = {"success": True, "build_id": "recorded",
                                                  "stages": 3, "stages_placed": 3, "stage_delay_ticks": 3}
    result = await starlark.handle_place_starlark_structure(api, BUILT["artifact_id"], 10, 64, 20)
    data = checked(result)
    args, kwargs = api.place_nbt_structure_bytes.await_args
    assert args[0] == b"final"
    provenance = kwargs.pop("provenance")
    assert kwargs == {"stages": [b"s0", b"s1", b"s4"], "stage_delay_ticks": 3}
    assert provenance["kind"] == "starlark" and provenance["artifact_id"] == BUILT["artifact_id"]
    assert data["placement"]["stages_placed"] == 3
    assert "Installed in 3 stages, 3 ticks apart" in result.content[0].text


async def test_staged_dry_run_skips_stage_downloads(clients):
    api, service = clients
    service.get_artifact.return_value = deepcopy(STAGED)
    api.place_nbt_structure_bytes.return_value = {"success": True, "dry_run": True}
    await starlark.handle_place_starlark_structure(api, BUILT["artifact_id"], 10, 64, 20, dry_run=True)
    service.get_artifact_nbt.assert_awaited_once_with(BUILT["artifact_id"])
    assert "stages" not in api.place_nbt_structure_bytes.await_args.kwargs


async def test_staged_build_summary_mentions_stages(clients):
    api, service = clients
    service.build.return_value = deepcopy(STAGED)
    result = await starlark.handle_build_starlark_structure(api, "source")
    assert checked(result)["stages"] == STAGED["stages"]
    assert "3 install stages, 3 ticks apart" in result.content[0].text


def library_meta(**overrides):
    meta = deepcopy(META)
    meta["versions"][1].update(props={"height": 4, "roof": "slate"}, root_size=None)
    meta.update(overrides)
    return meta


async def test_build_from_library_uses_saved_source_and_props(clients):
    api, service = clients
    service.get_library_entry.return_value = library_meta()
    service.get_library_source.return_value = (2, "LIB SOURCE")
    result = await starlark.handle_build_starlark_structure(
        api, library="pillar", props={"height": 6}, placement={"x": 1, "y": 64, "z": 2})
    data = checked(result)
    service.get_library_source.assert_awaited_once_with("pillar", None)
    service.build.assert_awaited_once_with("LIB SOURCE", entry="build", props={"height": 6, "roof": "slate"},
                                           root_size=None)
    assert data["library"] == "pillar@2"
    provenance = api.place_nbt_structure_bytes.await_args.kwargs["provenance"]
    assert provenance["source"] == "LIB SOURCE"
    assert provenance["details"]["library"] == "pillar@2"
    assert "Built library script pillar@2" in result.content[0].text


async def test_build_from_old_deprecated_library_version_warns(clients):
    api, service = clients
    service.get_library_entry.return_value = library_meta(
        deprecated={"reason": "leaky roof", "replaced_by": "pillar_two"})
    service.get_library_source.return_value = (1, "OLD")
    text = (await starlark.handle_build_starlark_structure(api, library="pillar@1")).content[0].text
    service.get_library_source.assert_awaited_once_with("pillar", 1)
    assert "pillar is deprecated: leaky roof. Use pillar_two instead." in text
    assert "not the latest version (v2)" in text


@pytest.mark.parametrize("kwargs", [{}, {"source": "x", "library": "pillar"}, {"library": "Bad Name"}])
async def test_build_library_argument_errors(clients, kwargs):
    api, service = clients
    result = await starlark.handle_build_starlark_structure(api, **kwargs)
    assert result.isError
    service.build.assert_not_called()


async def test_build_unknown_library_script(clients):
    api, service = clients
    request = httpx.Request("GET", "http://service/library/missing")
    service.get_library_entry.side_effect = httpx.HTTPStatusError(
        "missing", request=request, response=httpx.Response(404, json={"detail": "library entry 'missing' not found"},
                                                            request=request))
    result = await starlark.handle_build_starlark_structure(api, library="missing")
    assert result.isError and "not found" in result.content[0].text
    service.build.assert_not_called()


async def test_search_marks_deprecated_and_lists_params(clients):
    api, service = clients
    service.search_library.return_value = {"results": [{
        "name": "pillar", "latest": 2, "title": "Stone pillar", "description": "A column", "tags": [],
        "size": [1, 3, 1], "exports": [], "params": [{"name": "height", "default": 3}],
        "load_path": "../library/pillar/v2.star", "deprecated": {"reason": "old", "replaced_by": None},
    }]}
    text = (await starlark.handle_search_starlark_library(api, include_deprecated=True)).content[0].text
    assert service.search_library.await_args.kwargs["include_deprecated"] is True
    assert "pillar@2 [DEPRECATED]" in text and "entry params: height=3" in text
    assert "pillar is deprecated: old." in text


async def test_deprecate_and_undo(clients):
    api, service = clients
    service.deprecate_library.return_value = {"ok": True, "name": "pillar", "latest": 2,
                                              "deprecated": {"reason": "old", "replaced_by": "pillar_two@1"}}
    text = (await starlark.handle_deprecate_starlark_script(api, "pillar", reason="old",
                                                            replaced_by="pillar_two@1")).content[0].text
    service.deprecate_library.assert_awaited_once_with("pillar", {"reason": "old", "replaced_by": "pillar_two@1"})
    assert "Use pillar_two@1 instead" in text and "stay loadable" in text
    service.deprecate_library.return_value = {"ok": True, "name": "pillar", "latest": 2, "deprecated": None}
    text = (await starlark.handle_deprecate_starlark_script(api, "pillar", undo=True)).content[0].text
    assert service.deprecate_library.await_args.args == ("pillar", {"undo": True})
    assert "no longer deprecated" in text
    service.deprecate_library.side_effect = status_error(400, "reason is required to deprecate a library entry")
    result = await starlark.handle_deprecate_starlark_script(api, "pillar")
    assert result.isError and "reason is required" in result.content[0].text


SUPPORT = {
    "version": 1, "count": 7, "by_block": {"lantern": 6, "oak_door": 1},
    "issues": [
        {"block": "lantern", "pos": [8, 2, 2], "needs": "a block below whose top covers its centre", "found": "chest",
         "support_pos": [8, 1, 2], "component": "Village_house"},
        *[{"block": "lantern", "pos": [x, 4, 0], "needs": "a block below whose top covers its centre",
           "found": "oak_leaves", "support_pos": [x, 3, 0]} for x in range(5)],
        {"block": "oak_door", "pos": [1, 2, 1], "needs": "its lower half below",
         "found": "oak_door (itself unsupported)", "support_pos": [1, 1, 1], "cascade": True},
    ],
}


async def test_build_warns_about_unsupported_blocks(clients):
    api, service = clients
    service.build.return_value["support"] = deepcopy(SUPPORT)
    result = await starlark.handle_build_starlark_structure(api, "source")
    assert checked(result)["support"]["count"] == 7
    text = result.content[0].text
    assert "Support warning: 7 block(s) would drop when placed" in text
    assert "(lantern x6, oak_door x1)" in text
    assert "lantern at (8, 2, 2) in Village_house needs a block below whose top covers its centre, found chest" in text
    assert "+2 more" in text


async def test_clean_build_and_placement_have_no_support_warning(clients):
    api, service = clients
    service.build.return_value["support"] = {"version": 1, "count": 0, "by_block": {}, "issues": []}
    result = await starlark.handle_build_starlark_structure(api, "source")
    assert "Support warning" not in result.content[0].text


async def test_place_and_save_repeat_the_support_warning(clients):
    api, service = clients
    service.get_artifact.return_value["support"] = deepcopy(SUPPORT)
    placed = await starlark.handle_place_starlark_structure(api, BUILT["artifact_id"], 1, 65, 2)
    assert checked(placed)["placement"]["status"] == "placed"
    assert "Support warning: 7 block(s)" in placed.content[0].text
    service.save_library.return_value = {**deepcopy(SAVED), "support": deepcopy(SUPPORT)}
    saved = await starlark.handle_save_starlark_script(api, "pillar", artifact_id="slk_0123456789abcdef")
    assert "Support warning: 7 block(s)" in saved.content[0].text


def test_cascade_issue_is_explained():
    text = starlark.support_text({**SUPPORT, "count": 1, "issues": [SUPPORT["issues"][-1]]})
    assert "oak_door at (1, 2, 1) needs its lower half below, found oak_door (itself unsupported) once its own support drops" in text


async def test_placement_names_the_build(clients):
    api, service = clients
    service.get_artifact.return_value = {**deepcopy(BUILT), "root_component": "Windmill"}
    api.place_nbt_structure_bytes.return_value = {"success": True, "build_id": "b1", "build_name": "North mill"}
    result = await starlark.handle_place_starlark_structure(api, BUILT["artifact_id"], 1, 65, 2, name="North mill")
    data = checked(result)
    kwargs = api.place_nbt_structure_bytes.await_args.kwargs
    assert kwargs["name"] == "North mill"
    # Without a chosen name the mod names the build after the root component.
    assert kwargs["provenance"]["details"]["root_component"] == "Windmill"
    assert data["placement"]["build_name"] == "North mill"
    assert "(North mill)" in result.content[0].text


async def test_build_placement_takes_a_name_and_rejects_long_ones(clients):
    api, _ = clients
    checked(await starlark.handle_build_starlark_structure(
        api, "source", placement={"x": 0, "y": 64, "z": 0, "name": "Bakery"}))
    assert api.place_nbt_structure_bytes.await_args.kwargs["name"] == "Bakery"
    data = checked(await starlark.handle_place_starlark_structure(api, BUILT["artifact_id"], 0, 64, 0, name="x" * 256))
    assert data["ok"] is False


def test_place_tools_advertise_a_build_name():
    tools = {tool.name: tool for tool in TOOL_SCHEMAS}
    for name in ("place_starlark_structure", "place_schematic", "place_nbt_structure", "revise_build"):
        assert "Defaults to" in tools[name].inputSchema["properties"]["name"]["description"] or name == "revise_build"
    assert "name" in tools["build_starlark_structure"].inputSchema["properties"]["placement"]["properties"]
