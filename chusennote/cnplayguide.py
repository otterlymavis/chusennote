"""CNプレイガイド search.

CN Playguide's keyword search (``/evt/cttop.aspx?pgt=Search``) is a plain
server-rendered page that its robots.txt allows. Each result lists one event
with its current sale ("M/D(曜) HH:MMまで先行抽選予約受付中"), show dates and
venue. The page and its query are Shift_JIS (Windows-31J).

The show dates carry no year, so they are only shown as text. An open lottery's
closing date is the next such day from today: a lottery still taking
applications cannot have closed already.
"""

from __future__ import annotations

import dataclasses
import datetime as dt
import html
import http.client
import re
import urllib.parse

from .models import TicketRound
from .netio import request_html
from .util import clean_text, infer_membership_required, infer_round_type, is_web_url, parse_round_number

CN_SEARCH_URL = "https://www.cnplayguide.com/evt/cttop.aspx"
CN_EVENT_BASE = "https://www.cnplayguide.com/evt/"
CN_MAX_EVENTS = 3
CN_CONFIDENCE = 80
CN_LABEL = "CNプレイガイド"

CN_ROW_RE = re.compile(r'<a id="[^"]*kouenNameHyperLink" href="([^"]+)">(.*?)</a>', re.S)
CN_STATUS_RE = re.compile(r'<span class="uketukejoukyou">(.*?)</span>', re.S)
CN_STATE_RE = re.compile(r'<span class="HatubaiIcon">(.*?)</span>', re.S)
CN_DATES_RE = re.compile(r'jouenDateLabel">(.*?)</span>', re.S)
CN_VENUE_RE = re.compile(r'kaijoNameLabel">(.*?)</span>', re.S)
CN_OPEN_RE = re.compile(r"^(\d{1,2})/(\d{1,2})\([^)]*\)\s*\d{1,2}:\d{2}まで(.+?)受付中$")
CN_TAG_RE = re.compile(r"<[^>]+>")


@dataclasses.dataclass(frozen=True)
class CnEvent:
    title: str
    url: str
    status: str
    state: str
    dates: str
    venue: str


def cn_text(value: str) -> str:
    return clean_text(html.unescape(CN_TAG_RE.sub(" ", value)))


def cn_quote(keyword: str) -> str:
    """Percent-encodes ``keyword`` as Windows-31J, dropping characters it lacks."""
    encoded = bytearray()
    for character in keyword:
        try:
            encoded += character.encode("cp932")
        except UnicodeEncodeError:
            continue
    return urllib.parse.quote(bytes(encoded), safe="")


def cn_search_url(keyword: str) -> str:
    return f"{CN_SEARCH_URL}?pgt=Search&Keyword={cn_quote(keyword)}&rNum=1"


def parse_cn_listings(page: str) -> list[CnEvent]:
    """Events from a CN Playguide search result page."""
    matches = list(CN_ROW_RE.finditer(page))
    events: list[CnEvent] = []
    for index, match in enumerate(matches):
        end = matches[index + 1].start() if index + 1 < len(matches) else len(page)
        row = page[match.end() : end]
        title = cn_text(match.group(2))
        url = urllib.parse.urljoin(CN_EVENT_BASE, html.unescape(match.group(1)))
        if not title or not is_web_url(url):
            continue

        def field(pattern: re.Pattern[str]) -> str:
            found = pattern.search(row)
            return cn_text(found.group(1)) if found else ""

        venue = field(CN_VENUE_RE)
        events.append(
            CnEvent(
                title=title,
                url=url,
                status=field(CN_STATUS_RE),
                state=field(CN_STATE_RE),
                dates=field(CN_DATES_RE),
                venue=venue.removeprefix("会場名－").strip(),
            )
        )
    return events


def search_cn(keyword: str) -> list[CnEvent]:
    """CN Playguide's listings for ``keyword``; ``[]`` when it cannot be read."""
    keyword = clean_text(keyword)
    if not keyword or not cn_quote(keyword):
        return []
    try:
        return parse_cn_listings(request_html(cn_search_url(keyword)))
    except (OSError, ValueError, LookupError, http.client.HTTPException):
        return []


# CN states days in Japan time, which has no daylight saving.
JAPAN_TZ = dt.timezone(dt.timedelta(hours=9))


def cn_today(now: dt.datetime | None = None) -> dt.date:
    """Today in Japan, for dating open lotteries; tests pin it."""
    return (now or dt.datetime.now(JAPAN_TZ)).astimezone(JAPAN_TZ).date()


def cn_next_date(month: int, day: int, today: dt.date) -> str | None:
    """The next ``month``/``day`` on or after ``today``, as an ISO date."""
    for year in (today.year, today.year + 1):
        try:
            candidate = dt.date(year, month, day)
        except ValueError:
            continue
        if candidate >= today:
            return candidate.isoformat()
    return None


def cn_sale_round(event: CnEvent, today: dt.date | None = None) -> TicketRound | None:
    """A round for an open lottery, closing on its stated day; else ``None``.

    First-come sales already on sale and closed sales add no round.
    """
    found = CN_OPEN_RE.match(event.status)
    if not found or "抽選" not in found.group(3):
        return None
    application_end = cn_next_date(int(found.group(1)), int(found.group(2)), today or cn_today())
    if application_end is None:
        return None
    name = clean_text(found.group(3))
    round_type = infer_round_type(name)
    return TicketRound(
        source="cnplayguide",
        url=event.url,
        name=name,
        evidence=event.status,
        round_number=parse_round_number(name),
        platform="cnplayguide",
        application_end_at=application_end,
        confidence=CN_CONFIDENCE,
        round_type=round_type if round_type != "unknown" else "platform",
        membership_required=infer_membership_required(name, event.status),
    )


def cn_event_rounds(events: list[CnEvent], today: dt.date | None = None) -> list[TicketRound]:
    return [ticket for event in events if (ticket := cn_sale_round(event, today)) is not None]


def cn_event_summary(event: CnEvent) -> str:
    """A one-line description for search results: sale, show dates and venue."""
    parts = [CN_LABEL, event.status or event.state, event.dates, event.venue]
    return " · ".join(part for part in parts if part)


def cn_event_code(url: str) -> str | None:
    """The ``ecd`` event code of a CN Playguide event page."""
    parsed = urllib.parse.urlparse(url)
    if parsed.netloc.lower().removeprefix("www.") != "cnplayguide.com":
        return None
    values = urllib.parse.parse_qs(parsed.query).get("ecd") or []
    return values[0].upper() if values and values[0] else None
