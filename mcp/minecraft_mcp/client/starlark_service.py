"""Client for the optional Starlark build service."""

from __future__ import annotations

from typing import Any, Optional

import httpx


class StarlarkServiceClient:
    def __init__(self, base_url: str):
        self.base_url = base_url.rstrip("/")

    async def build(
        self,
        source: str,
        entry: str = "build",
        props: Optional[dict[str, Any]] = None,
        root_size: Optional[list[int]] = None,
    ) -> dict[str, Any]:
        body: dict[str, Any] = {"source": source, "entry": entry, "props": props or {}}
        if root_size is not None:
            body["root_size"] = root_size
        # Must exceed the service's own build timeout so timeouts surface as
        # structured diagnostics, not client-side aborts.
        async with httpx.AsyncClient(timeout=60.0) as client:
            response = await client.post(f"{self.base_url}/build", json=body)
            response.raise_for_status()
            return response.json()

    async def get_artifact(self, artifact_id: str) -> dict[str, Any]:
        async with httpx.AsyncClient(timeout=10.0) as client:
            response = await client.get(f"{self.base_url}/artifacts/{artifact_id}")
            response.raise_for_status()
            return response.json()

    async def get_artifact_source(self, artifact_id: str) -> str:
        """The script an artifact was compiled from (404 once the artifact is evicted)."""
        async with httpx.AsyncClient(timeout=10.0) as client:
            response = await client.get(f"{self.base_url}/artifacts/{artifact_id}/source")
            response.raise_for_status()
            return response.text

    async def get_artifact_nbt(self, artifact_id: str, stage: Optional[int] = None) -> bytes:
        """The artifact's structure NBT, or one install stage of a staged build."""
        params = {"stage": stage} if stage is not None else None
        async with httpx.AsyncClient(timeout=30.0) as client:
            response = await client.get(f"{self.base_url}/artifacts/{artifact_id}/nbt", params=params)
            response.raise_for_status()
            return response.content

    async def get_artifact_image(self, artifact_id: str, view: str = "sheet",
                                 max_px: Optional[int] = None) -> bytes:
        # The first request for an artifact renders all views (service timeout 30s by default).
        params = {"max_px": max_px} if max_px is not None else None
        async with httpx.AsyncClient(timeout=45.0) as client:
            response = await client.get(f"{self.base_url}/artifacts/{artifact_id}/images/{view}", params=params)
            response.raise_for_status()
            return response.content

    async def get_artifact_preview(self, artifact_id: str, view: str = "sheet", max_px: Optional[int] = None,
                                   cut: Optional[dict[str, int]] = None,
                                   annotate: bool = True) -> tuple[bytes, dict[str, str]]:
        """Image plus the service's info headers (X-Artifact-Size, X-Preview-Floors).

        `cut` is at most one of {"cut_x"|"cut_y"|"cut_z": local coordinate}. `annotate=False` asks for
        single views without the map frame (coordinate grid, spot heights, scale bar).
        """
        params: dict[str, Any] = dict(cut or {})
        if max_px is not None:
            params["max_px"] = max_px
        if not annotate:
            params["annotate"] = "false"
        async with httpx.AsyncClient(timeout=45.0) as client:
            response = await client.get(f"{self.base_url}/artifacts/{artifact_id}/images/{view}", params=params or None)
            response.raise_for_status()
            return response.content, {key: response.headers[key] for key in ("x-artifact-size", "x-preview-floors")
                                      if key in response.headers}

    async def upload_render(self, data: bytes, origin: Optional[str] = None,
                            world: Optional[str] = None) -> dict[str, Any]:
        """Store a captured world region (gzipped structure NBT) for rendering; returns its rgn_ artifact id."""
        headers = {"Content-Type": "application/octet-stream"}
        if origin:
            headers["X-Region-Origin"] = origin
        if world:
            headers["X-Region-World"] = world
        async with httpx.AsyncClient(timeout=60.0) as client:
            response = await client.post(f"{self.base_url}/renders", content=data, headers=headers)
            response.raise_for_status()
            return response.json()

    async def get_catalog(self, topic: str = "quickstart", component: str | None = None) -> str:
        async with httpx.AsyncClient(timeout=10.0) as client:
            params = {"component": component} if component is not None else {"topic": topic}
            response = await client.get(f"{self.base_url}/docs/catalog", params=params)
            response.raise_for_status()
            return response.text

    async def list_examples(self) -> dict[str, Any]:
        async with httpx.AsyncClient(timeout=10.0) as client:
            response = await client.get(f"{self.base_url}/examples")
            response.raise_for_status()
            return response.json()

    async def get_example(self, name: str) -> str:
        async with httpx.AsyncClient(timeout=10.0) as client:
            response = await client.get(f"{self.base_url}/examples/{name}")
            response.raise_for_status()
            return response.text

    async def save_library(self, body: dict[str, Any]) -> dict[str, Any]:
        # Saving compiles the script first, so allow the same headroom as build().
        async with httpx.AsyncClient(timeout=60.0) as client:
            response = await client.post(f"{self.base_url}/library", json=body)
            response.raise_for_status()
            return response.json()

    async def search_library(self, **params: Any) -> dict[str, Any]:
        async with httpx.AsyncClient(timeout=10.0) as client:
            query = {key: value for key, value in params.items() if value is not None}
            response = await client.get(f"{self.base_url}/library/search", params=query)
            response.raise_for_status()
            return response.json()

    async def get_library_entry(self, name: str) -> dict[str, Any]:
        async with httpx.AsyncClient(timeout=10.0) as client:
            response = await client.get(f"{self.base_url}/library/{name}")
            response.raise_for_status()
            return response.json()

    async def deprecate_library(self, name: str, body: dict[str, Any]) -> dict[str, Any]:
        async with httpx.AsyncClient(timeout=10.0) as client:
            response = await client.post(f"{self.base_url}/library/{name}/deprecate", json=body)
            response.raise_for_status()
            return response.json()

    async def get_library_source(self, name: str, version: int | None = None) -> tuple[int, str]:
        async with httpx.AsyncClient(timeout=10.0) as client:
            params = {"version": version} if version is not None else {}
            response = await client.get(f"{self.base_url}/library/{name}/source", params=params)
            response.raise_for_status()
            return int(response.headers["x-library-version"]), response.text
