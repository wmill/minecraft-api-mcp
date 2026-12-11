"""The README's tool list is generated from the schemas (minecraft_mcp/tools/catalog.py)."""

import re
from collections import Counter
from pathlib import Path

from minecraft_mcp.tools import catalog
from minecraft_mcp.tools.registry import TOOL_HANDLERS
from minecraft_mcp.tools.schemas import TOOL_SCHEMAS

REGEN = "run `uv run python -m minecraft_mcp.tools.catalog --write`"


def test_every_tool_is_listed_once():
    listed = Counter(name for _, names, _ in catalog.SECTIONS for name in names)
    tools = {tool.name for tool in TOOL_SCHEMAS}
    assert not [name for name, count in listed.items() if count > 1], "listed twice"
    assert sorted(tools - set(listed)) == [], "add these tools to a section in catalog.SECTIONS"
    assert sorted(set(listed) - tools) == [], "these listed tools no longer exist"
    assert tools == set(TOOL_HANDLERS)


def test_readme_is_up_to_date():
    readme = catalog.README.read_text()
    assert catalog.replace_block(readme, catalog.render()) == readme, f"README.md tool list is stale; {REGEN}"


def test_readme_doc_links_exist():
    for link in re.findall(r"\]\((\.\./docs/[^)]+)\)", catalog.render()):
        assert (catalog.README.parent / link).is_file(), link


def test_summary_takes_the_first_sentence():
    assert catalog.summary("Place it.  Then check (e.g. this). More") == "Place it."
    assert catalog.summary("Use e.g. find_plot first. Next") == "Use e.g. find_plot first."
    assert catalog.summary("No full stop") == "No full stop"
    assert catalog.summary("word " * 100).endswith(" ...")
