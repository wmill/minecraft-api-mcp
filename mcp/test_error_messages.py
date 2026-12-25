from unittest.mock import AsyncMock

import httpx
import pytest

from minecraft_mcp.handlers.prefabs import handle_place_sign
from minecraft_mcp.utils.formatting import format_error_response


def status_error(status, **body):
    request = httpx.Request("POST", "http://localhost:7070/api/world/prefabs/sign")
    response = httpx.Response(status, request=request, **body)
    return httpx.HTTPStatusError(f"Client error '{status}'", request=request, response=response)


async def test_tool_shows_the_servers_reason():
    client = AsyncMock()
    client.place_sign.side_effect = status_error(400, json={"error": "Block is not a sign: minecraft:stone"})
    result = await handle_place_sign(client, 0, 64, 0, "minecraft:stone")
    assert result.content[0].text == "Error placing sign: Block is not a sign: minecraft:stone (HTTP 400)"


@pytest.mark.parametrize("body", [{"text": "Bad gateway"}, {"json": ["x"]}, {"json": {"error": None}}, {"json": {}}])
def test_falls_back_when_there_is_no_reason(body):
    text = format_error_response(status_error(502, **body), "placing sign").content[0].text
    assert text.startswith("Error placing sign: Client error '502'")
