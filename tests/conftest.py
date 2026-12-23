import pytest

from chusennote import pia


@pytest.fixture(autouse=True)
def no_live_pia_search(monkeypatch):
    """Keep tests off the real Pia site: its search answers as unreachable
    unless a test serves its own listing."""

    def unreachable(url, params=None):
        raise OSError("Pia is not reachable in tests")

    monkeypatch.setattr(pia, "request_html", unreachable)
