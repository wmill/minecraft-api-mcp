"""The text summary is copied into structured content for clients that only show structured content."""

from mcp.types import CallToolResult, ImageContent, TextContent

from minecraft_mcp.utils.formatting import with_text_summary


def result(*texts, structured=None, image=False):
    content = [TextContent(type="text", text=t) for t in texts]
    if image:
        content.append(ImageContent(type="image", data="aW1hZ2U=", mimeType="image/png"))
    return CallToolResult(content=content, structuredContent=structured)


def test_summary_goes_first_and_data_is_kept():
    out = with_text_summary(result("Plot 1: flat\nHint: lock it", structured={"success": True, "plots": [1]}))
    assert list(out.structuredContent) == ["text", "success", "plots"]
    assert out.structuredContent["text"] == "Plot 1: flat\nHint: lock it"
    assert out.structuredContent["plots"] == [1]


def test_text_blocks_are_joined_and_images_kept():
    out = with_text_summary(result("one", "two", structured={"ok": True}, image=True))
    assert out.structuredContent["text"] == "one\ntwo"
    assert len(out.content) == 3


def test_original_result_is_not_mutated():
    original = result("summary", structured={"ok": True})
    with_text_summary(original)
    assert original.structuredContent == {"ok": True}


def test_json_dumps_are_not_repeated():
    original = result('{"locks": []}', structured={"locks": []})
    assert with_text_summary(original) is original


def test_left_alone_without_structured_content_text_or_when_key_taken():
    for original in (result("plain text"), result(structured={"ok": True}), result("  ", structured={"ok": True}),
                     result("summary", structured={"text": "own"})):
        assert with_text_summary(original) is original
