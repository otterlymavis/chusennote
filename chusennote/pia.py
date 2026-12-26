"""Pia (チケットぴあ) ticket search.

Pia's search page loads its result list from ``/pia/rlsInfo.do``, a plain HTML
fragment that Pia's robots.txt does not restrict. Each event in it lists its
sale rounds (lotteries, presales, general sale) with their status and dates,
so a keyword watch can get rounds without parsing Pia's event pages.

eplus and Lawson Ticket have no equivalent: eplus's robots.txt disallows its
search for every crawler, and Lawson Ticket refuses non-browser clients, so
both stay as plain search links (:func:`chusennote.extract.portal_search_links`).

Depends only on the :mod:`chusennote.models`, :mod:`chusennote.util` and
:mod:`chusennote.netio` leaf modules.
"""

from __future__ import annotations

import dataclasses
import html
import http.client
import re
import unicodedata
import urllib.parse

from .models import TicketRound
from .netio import request_html
from .util import clean_text, infer_membership_required, infer_round_type, is_web_url, parse_round_number

PIA_SEARCH_URL = "https://t.pia.jp/pia/rlsInfo.do"
PIA_MAX_EVENTS = 3
PIA_CONFIDENCE = 80

PIA_LOTTERY_OPEN = "抽選受付中"
PIA_SALE_UPCOMING = "発売前"
PIA_LOTTERY_UPCOMING = ("抽選受付前", "受付前")


@dataclasses.dataclass(frozen=True)
class PiaSale:
    """One sale round of a Pia event, as its search listing shows it."""

    title: str
    url: str
    status: str
    period: str
    start_date: str | None
    end_date: str | None
    venues: tuple[str, ...]


@dataclasses.dataclass(frozen=True)
class PiaEvent:
    title: str
    url: str
    sales: tuple[PiaSale, ...]


def pia_search_params(keyword: str) -> dict[str, str]:
    """The query Pia's own search page sends for its result list."""
    return {
        "kw": keyword,
        "cAsgnFlg": "false",
        "bAsgnFlg": "false",
        "includeSaleEnd": "false",
        "page": "1",
        "responsive": "true",
        "noConvert": "true",
        "searchMode": "1",
        "mode": "2",
        "dispMode": "1",
    }


def pia_text(value: str) -> str:
    return clean_text(html.unescape(re.sub(r"<[^>]+>", " ", value)))


def pia_iso_date(value: str) -> str | None:
    match = re.search(r"(\d{4})/(\d{1,2})/(\d{1,2})", value)
    if not match:
        return None
    return f"{int(match.group(1)):04d}-{int(match.group(2)):02d}-{int(match.group(3)):02d}"


def parse_pia_venues(place: str) -> tuple[str, ...]:
    """Venue names with their prefecture, e.g. ``サンシャイン劇場(東京都)``.

    An event at several venues shows a summary ("東京都／大阪府") and lists
    each venue hidden after it; the summary is dropped then.
    """
    entries: list[tuple[bool, str, str]] = []
    pattern = (
        r'<span itemprop="name"([^>]*)>([^<]*)</span>\s*\(?\s*'
        r'(?:<span itemprop="address"[^>]*>\s*<span\s+itemprop="addressRegion">([^<]*)</span>)?'
    )
    for match in re.finditer(pattern, place):
        hidden = "display: none" in match.group(1)
        entries.append((hidden, pia_text(match.group(2)), pia_text(match.group(3) or "")))
    if any(hidden for hidden, _, _ in entries):
        entries = [entry for entry in entries if entry[0]]
    venues: list[str] = []
    for _, name, region in entries:
        if not name:
            continue
        venue = f"{name}({region})" if region and region != name else name
        if venue not in venues:
            venues.append(venue)
    return tuple(venues)


def parse_pia_sale(row: str, event_url: str) -> PiaSale | None:
    title_match = re.search(r'<li class="is_title">(.*?)</li>', row, flags=re.DOTALL)
    status_match = re.search(r'<li class="is_status">(.*?)</li>', row, flags=re.DOTALL)
    if not title_match or not status_match:
        return None
    status_html = status_match.group(1)
    label_match = re.search(r"<span[^>]*>(.*?)</span>", status_html, flags=re.DOTALL)
    status = pia_text(label_match.group(1)) if label_match else ""
    period = pia_text(status_html[label_match.end() :] if label_match else status_html)
    link_match = re.search(r'<a href="([^"]+)"', row)
    url = html.unescape(link_match.group(1)) if link_match else event_url
    if not is_web_url(url):
        url = event_url
    start = re.search(r'itemprop="startDate" datetime="(\d{4}-\d{2}-\d{2})', row)
    end = re.search(r'itemprop="endDate" datetime="(\d{4}-\d{2}-\d{2})', row)
    place = re.search(r'<li class="is_place"[^>]*>(.*?)</li>', row, flags=re.DOTALL)
    return PiaSale(
        title=pia_text(title_match.group(1)),
        url=url,
        status=status,
        period=period,
        start_date=start.group(1) if start else None,
        end_date=end.group(1) if end else (start.group(1) if start else None),
        venues=parse_pia_venues(place.group(1)) if place else (),
    )


def parse_pia_listings(html_text: str) -> list[PiaEvent]:
    """Events and their sale rounds from a Pia ``rlsInfo.do`` result page."""
    events: list[PiaEvent] = []
    chunks = re.split(r'<section class="sales_data">', html_text)[1:]
    for chunk in chunks:
        heading = re.search(
            r'<h3 class="sales_data_title">\s*<a href="([^"]+)"[^>]*>(.*?)</a>', chunk, flags=re.DOTALL
        )
        if not heading:
            continue
        url = html.unescape(heading.group(1))
        title = pia_text(heading.group(2))
        if not title or not is_web_url(url):
            continue
        sales = []
        for row in re.findall(r'<div class="event_link"(.*?)</div>', chunk, flags=re.DOTALL):
            sale = parse_pia_sale(row, url)
            if sale is not None:
                sales.append(sale)
        events.append(PiaEvent(title=title, url=url, sales=tuple(sales)))
    return events


def search_pia(keyword: str) -> list[PiaEvent]:
    """Pia's listings for ``keyword``; ``[]`` when Pia cannot be reached."""
    keyword = clean_text(keyword)
    if not keyword:
        return []
    try:
        return parse_pia_listings(request_html(PIA_SEARCH_URL, pia_search_params(keyword)))
    # LookupError: a charset Python cannot decode; HTTPException: a cut-off
    # or malformed response.
    except (OSError, ValueError, LookupError, http.client.HTTPException):
        return []


def pia_round_name(sale: PiaSale) -> str:
    """The round part of a listing title.

    Pia titles rounds as ``<event>★2次受付〔東京〕`` or ``一般発売／<event>``.
    """
    name = sale.title
    if "★" in name:
        name = name.split("★", 1)[1]
    elif "／" in name:
        name = name.split("／", 1)[0]
    name = clean_text(name.strip("★☆／ 　"))
    if name and name != sale.title:
        return name
    return "先行抽選" if "抽選" in sale.status else "一般発売"


def pia_sale_round(sale: PiaSale) -> TicketRound | None:
    """A ticket round for a sale with dates still ahead, or ``None``.

    An open lottery lists only its closing date; its opening date is left
    unknown rather than guessed. On-sale, sold-out and ended rounds have no
    date to remind about and are skipped (the event page stays a ticket link).
    """
    application_start = application_end = general_sale = None
    if sale.status == PIA_LOTTERY_OPEN:
        if "～" not in sale.period:
            return None
        application_end = pia_iso_date(sale.period.split("～", 1)[1])
    elif sale.status in PIA_LOTTERY_UPCOMING:
        before, _, after = sale.period.partition("～")
        application_start = pia_iso_date(before)
        application_end = pia_iso_date(after) if after else None
    elif sale.status == PIA_SALE_UPCOMING:
        general_sale = pia_iso_date(sale.period)
    else:
        return None
    if not (application_start or application_end or general_sale):
        return None
    name = pia_round_name(sale)
    evidence = clean_text(f"{sale.status} {sale.period}")
    round_type = infer_round_type(name)
    if round_type == "unknown":
        round_type = "general" if general_sale and not (application_start or application_end) else "platform"
    return TicketRound(
        source="pia",
        url=sale.url,
        name=name,
        general_sale_date=general_sale,
        evidence=evidence,
        round_number=parse_round_number(name),
        platform="pia",
        application_start_at=application_start,
        application_end_at=application_end,
        confidence=PIA_CONFIDENCE,
        round_type=round_type,
        membership_required=infer_membership_required(name, evidence),
    )


def pia_event_rounds(events: list[PiaEvent]) -> list[TicketRound]:
    rounds: list[TicketRound] = []
    for event in events:
        for sale in event.sales:
            ticket = pia_sale_round(sale)
            if ticket is not None:
                rounds.append(ticket)
    return rounds


def pia_event_summary(event: PiaEvent) -> str:
    """A one-line description for search results: status, dates and venue."""
    parts = ["チケットぴあ"]
    sale = event.sales[0] if event.sales else None
    if sale is not None:
        parts.append(clean_text(f"{sale.status} {sale.period}"))
        if sale.start_date:
            dates = sale.start_date if sale.end_date in (None, sale.start_date) else f"{sale.start_date}～{sale.end_date}"
            parts.append(dates)
        if sale.venues:
            parts.append("、".join(sale.venues[:2]))
    return " · ".join(part for part in parts if part)


def pia_normalize(value: str) -> str:
    """Lower case, full-width forms folded (Pia writes ``２０２７``)."""
    return clean_text(unicodedata.normalize("NFKC", value)).lower()


def pia_keyword_matches(keyword: str, text: str) -> bool:
    """Strict match for watches: the whole keyword, or every word of it."""
    normalized_keyword = pia_normalize(keyword)
    haystack = pia_normalize(text)
    if not normalized_keyword:
        return False
    if normalized_keyword in haystack:
        return True
    return all(token in haystack for token in normalized_keyword.split(" ") if token)


def pia_event_codes(url: str) -> frozenset[tuple[str, str]]:
    """The Pia event codes (``eventBundleCd``/``eventCd``) a Pia URL names."""
    parsed = urllib.parse.urlparse(url)
    host = parsed.netloc.lower().removeprefix("www.")
    if host not in {"t.pia.jp", "ticket.pia.jp"}:
        return frozenset()
    query = urllib.parse.parse_qs(parsed.query)
    return frozenset(
        (name, value) for name in ("eventBundleCd", "eventCd") for value in query.get(name, []) if value
    )


def pia_listed_codes(event: PiaEvent) -> frozenset[tuple[str, str]]:
    """Every event code an event's listing uses: its page and its sale rows."""
    codes = set(pia_event_codes(event.url))
    for sale in event.sales:
        codes |= pia_event_codes(sale.url)
    return frozenset(codes)
