import pytest

from minecraft_mcp import feedback


@pytest.fixture(autouse=True)
def _spy_mode_off(monkeypatch):
    """Keep tests from writing into a developer's SPY_DIR from mcp/.env."""
    monkeypatch.setenv("SPY_DIR", "")


@pytest.fixture(autouse=True)
def _feedback_dir(monkeypatch, tmp_path):
    """Send send_feedback notes to a per-test directory instead of the repo's feedback-data/."""
    monkeypatch.setenv("FEEDBACK_DIR", str(tmp_path / "feedback"))
    feedback.default_store.cache_clear()
    yield
    feedback.default_store.cache_clear()
