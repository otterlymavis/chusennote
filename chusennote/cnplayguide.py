"""CNプレイガイド search.

CN Playguide's keyword search (``/evt/cttop.aspx?pgt=Search``) is a plain
server-rendered page that its robots.txt allows. Each result lists one event
with its current sale ("M/D(曜) HH:MMまで先行抽選予約受付中"), show dates and
venue. The page and its query are Shift_JIS (Windows-31J).

The show dates carry no year, so they are only shown as text. An event page
lists every sale ("発売一覧") with its period, "12/11(金)10:00～ 12/21(月)23:59",
also without a year: the weekday fixes it. When the page cannot be read, the
listing's open lottery stands in, closing on the next such day from today (a
lottery still taking applications cannot have closed already).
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
CN_SALE_NAME_RE = re.compile(r'lblYoyakuKbnNm">(.*?)</span>', re.S)
CN_SALE_FROM_RE = re.compile(r'lblKikanFrom">(.*?)</span>', re.S)
CN_SALE_TO_RE = re.compile(r'lblKikanTo">(.*?)</span>', re.S)
CN_DAY_RE = re.compile(r"(\d{1,2})/(\d{1,2})(?:\(([月火水木金土日])\))?")
CN_WEEKDAYS = "月火水木金土日"


@dataclasses.dataclass(frozen=True)
class CnEvent:
    title: str
    url: str
    status: str
    state: str
    dates: str
    venue: str


@dataclasses.dataclass(frozen=True)
class CnSale:
    """A row of an event page's sales list; ``start`` and ``end`` as written."""

    name: str
    start: str
    end: str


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


def parse_cn_sales(html_text: str) -> list[CnSale]:
    """The sales list ("発売一覧") of a CN Playguide event page."""
    matches = list(CN_SALE_NAME_RE.finditer(html_text))
    sales: list[CnSale] = []
    for index, match in enumerate(matches):
        end = matches[index + 1].start() if index + 1 < len(matches) else len(html_text)
        row = html_text[match.end() : end]
        name = cn_text(match.group(1))
        if not name:
            continue
        start, until = (CN_SALE_FROM_RE.search(row), CN_SALE_TO_RE.search(row))
        sales.append(CnSale(name, cn_text(start.group(1)) if start else "", cn_text(until.group(1)) if until else ""))
    return sales


def cn_sale_date(text: str, today: dt.date) -> str | None:
    """The ISO date of a period end such as "12/21(月)23:59", year from its weekday.

    Of last, this and next year, one alone puts a day on a given weekday; with
    no weekday, the date nearest today is taken. "公演の3日前…まで" has no date.
    """
    found = CN_DAY_RE.match(text)
    if not found:
        return None
    month, day, weekday = int(found.group(1)), int(found.group(2)), found.group(3)
    candidates = []
    for year in (today.year - 1, today.year, today.year + 1):
        try:
            candidates.append(dt.date(year, month, day))
        except ValueError:
            continue
    if weekday:
        matching = [date for date in candidates if CN_WEEKDAYS[date.weekday()] == weekday]
        if len(matching) == 1:
            return matching[0].isoformat()
    if not candidates:
        return None
    return min(candidates, key=lambda date: abs((date - today).days)).isoformat()


def cn_page_sale_round(sale: CnSale, url: str, today: dt.date) -> TicketRound | None:
    """A round for a sale with a date still ahead, or ``None``.

    A lottery ("抽選") is an application period, kept until it closes; any
    other sale is its opening, kept until it opens (as for Pia).
    """
    start = cn_sale_date(sale.start, today)
    end = cn_sale_date(sale.end, today)
    now = today.isoformat()
    application_start = application_end = general_sale = None
    if "抽選" in sale.name:
        if not (end and end >= now or not end and start and start >= now):
            return None
        application_start, application_end = start, end
    elif start and start >= now:
        general_sale = start
    else:
        return None
    evidence = clean_text(f"{sale.name} {sale.start} {sale.end}")
    round_type = infer_round_type(sale.name)
    if round_type == "unknown":
        round_type = "general" if general_sale else "platform"
    return TicketRound(
        source="cnplayguide",
        url=url,
        name=sale.name,
        general_sale_date=general_sale,
        evidence=evidence,
        round_number=parse_round_number(sale.name),
        platform="cnplayguide",
        application_start_at=application_start,
        application_end_at=application_end,
        confidence=CN_CONFIDENCE,
        round_type=round_type,
        membership_required=infer_membership_required(sale.name, evidence),
    )


def cn_page_rounds(html_text: str, url: str, today: dt.date | None = None) -> list[TicketRound] | None:
    """Rounds from an event page's sales list; ``None`` when it has none."""
    sales = parse_cn_sales(html_text)
    if not sales:
        return None
    day = today or cn_today()
    return [ticket for sale in sales if (ticket := cn_page_sale_round(sale, url, day)) is not None]


def cn_event_page_rounds(url: str, today: dt.date | None = None) -> list[TicketRound] | None:
    """Rounds read from the event page at ``url``; ``None`` when it cannot be read."""
    try:
        return cn_page_rounds(request_html(url), url, today)
    except (OSError, ValueError, LookupError, http.client.HTTPException):
        return None


def cn_event_rounds(events: list[CnEvent], today: dt.date | None = None) -> list[TicketRound]:
    """Each event's rounds from its page, else its listing's open lottery."""
    rounds: list[TicketRound] = []
    for event in events:
        page_rounds = cn_event_page_rounds(event.url, today)
        if page_rounds is not None:
            rounds.extend(page_rounds)
        elif (ticket := cn_sale_round(event, today)) is not None:
            rounds.append(ticket)
    return rounds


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
