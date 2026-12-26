"""Read models: aggregate query views and exports for chusennote.

Builds the dashboard event feed, the upcoming-ticket priority list, the alert
feed, the API health summary, event detail, and the iCalendar export. Reads
through :mod:`chusennote.crud` and :mod:`chusennote.schema`; nothing in the
write path depends on this module.
"""

from __future__ import annotations

import dataclasses
import datetime as dt
import json
import re
import sqlite3
from collections.abc import Sequence

from .models import *  # noqa: F401,F403
from .util import *  # noqa: F401,F403
from .netio import *  # noqa: F401,F403
from .search import *  # noqa: F401,F403
from .extract import *  # noqa: F401,F403
from .schema import *  # noqa: F401,F403
from .crud import *  # noqa: F401,F403
from .storage import resolve_target


TOUR_CITY_KEYWORDS = (
    "東京", "大阪", "名古屋", "福岡", "札幌", "仙台", "横浜", "京都", "神戸", "広島",
    "金沢", "静岡", "北海道", "愛知", "兵庫", "群馬", "埼玉", "千葉", "神奈川", "新潟",
)
# Famous touring venues whose name does not contain their city.
VENUE_CITY_HINTS = (
    ("御園座", "名古屋"), ("梅田", "大阪"), ("有明", "東京"), ("EXシアター", "東京"),
    ("日生劇場", "東京"), ("帝国劇場", "東京"), ("博多座", "福岡"), ("南座", "京都"),
    ("シアターBRAVA", "大阪"), ("オリックス", "大阪"), ("キャナルシティ", "福岡"),
)
UNSPECIFIED_LOCATION = "公演共通 (all performances)"


def city_for_text(text: str) -> str:
    """Infer a city from free text via direct names then known venue hints."""
    for city in TOUR_CITY_KEYWORDS:
        if city in text:
            return city
    for hint, city in VENUE_CITY_HINTS:
        if hint in text:
            return city
    return ""


def detect_round_location(ticket: dict[str, object], venues: Sequence[str]) -> str:
    """Best-effort location for a round from its name, evidence, and venues."""
    name = clean_text(str(ticket.get("name") or ""))
    haystack = f"{name} {clean_text(str(ticket.get('evidence') or ''))}"
    city = city_for_text(haystack)
    if city:
        return city
    for venue in venues:
        if venue and venue in haystack:
            return city_for_text(venue) or venue
    if "追加公演" in name:
        return "追加公演"
    return ""


def tour_stops(venues: Sequence[str], event_dates: Sequence[str]) -> list[tuple[str, str, str]]:
    """Pair each venue with its performance period as (city, venue, date)."""
    stops: list[tuple[str, str, str]] = []
    for index, venue in enumerate(venues):
        date = event_dates[index] if index < len(event_dates) else ""
        stops.append((city_for_text(venue), venue, date))
    return stops


STATUS_LABELS = {
    "closing_soon": "Closing soon",
    "results_today": "Results today",
    "payment_due": "Payment due",
    "general_sale_soon": "General sale soon",
    "open": "Open now",
    "trade_open": "Resale open",
    "trade_closing_soon": "Resale closing soon",
    "upcoming": "Upcoming",
    "closed": "Closed",
}

EVENT_STATUS_LABELS = {
    "watching": "Watching",
    "official_found": "Official page found",
    "ticket_links_found": "Ticket links found",
    "lottery_found": "Ticket rounds found",
    "lottery_open": "Ticket window open",
}

ALERT_TYPE_LABELS = {
    "new_official_page": "Official page found",
    "new_ticket_link": "Ticket link found",
    "new_lottery_round": "New ticket round",
    "ticket_field_changed": "Ticket details changed",
    "lottery_opened": "Lottery opened",
    "lottery_closing_soon": "Lottery closing soon",
    "results_today": "Results today",
    "payment_due_soon": "Payment due soon",
    "general_sale_soon": "General sale soon",
    "trade_opened": "Official resale opened",
    "trade_closing_soon": "Official resale closing soon",
    "watch_failed": "Watch check failed",
    "watch_filtered": "Watch filtered",
}


def human_status(status: object) -> str:
    """A readable label for a ticket-round status code.

    The raw codes (``closing_soon``, ``results_today`` …) leaked straight into
    the apps. Map them to plain wording shared by every client; ``unknown`` and
    anything unrecognised render as empty so the UI can simply hide it.
    """
    return STATUS_LABELS.get(str(status or ""), "")


def human_event_status(status: object) -> str:
    """A readable label for a persisted event lifecycle status code."""
    return EVENT_STATUS_LABELS.get(str(status or ""), "")


def human_alert_type(alert_type: object) -> str:
    """A readable label while retaining stable alert identifiers for logic."""
    code = clean_text(str(alert_type or ""))
    if not code:
        return ""
    return ALERT_TYPE_LABELS.get(code, code.replace("_", " ").capitalize())


def human_alert_preferences(value: object) -> str:
    """Render the stored comma-separated alert keys without changing them."""
    labels = [human_alert_type(item) for item in str(value or "").split(",") if clean_text(item)]
    return ", ".join(label for label in labels if label) or "none"


ROUND_TYPE_LABELS = {
    "fc": "Fan club",
    "general": "General sale",
    "trade": "Resale",
    "official": "Official",
    "platform": "Platform presale",
}
MEMBERSHIP_LABELS = {
    "yes": "Membership required",
    "no": "No membership needed",
}
# The names the ticket sites go by, for the platform keys of TICKET_DOMAINS.
PLATFORM_LABELS = {
    "pia": "チケットぴあ",
    "eplus": "イープラス",
    "lawson": "ローチケ",
    "rakuten": "楽天チケット",
    "ticketboard": "チケボ",
    "cnplayguide": "CNプレイガイド",
    "toho-navi": "東宝ナビザーブ",
    "tv-asahi-ticket": "テレ朝チケット",
}


def round_type_label(round_type: object) -> str:
    """Readable round-type text; empty for unknown/unrecognised so the UI hides it."""
    return ROUND_TYPE_LABELS.get(str(round_type or ""), "")


def platform_label(platform: object) -> str:
    """The ticket site's own name; empty for other platforms, which the UI
    shows as they are."""
    return PLATFORM_LABELS.get(str(platform or ""), "")


def membership_label(membership: object) -> str:
    """Readable membership text; empty for unknown so the UI hides it."""
    return MEMBERSHIP_LABELS.get(str(membership or ""), "")


def round_schedule_label(round_info: dict[str, object]) -> str:
    """A compact "when do I act" line for a ticket round.

    The apps showed a round's name and status but not its dates — the whole
    point of the tool. Build one readable line from the date fields the API
    already carries, shared by every client so it renders identically.
    """
    def text(value: object) -> str:
        return clean_text(str(value or ""))

    parts: list[str] = []
    start, end = text(round_info.get("application_start_at")), text(round_info.get("application_end_at"))
    if start and end:
        parts.append(f"Apply {start} – {end}")
    elif start:
        parts.append(f"Apply from {start}")
    elif end:
        parts.append(f"Apply by {end}")
    if text(round_info.get("results_date")):
        parts.append(f"Results {text(round_info.get('results_date'))}")
    if text(round_info.get("payment_end_at")):
        parts.append(f"Pay by {text(round_info.get('payment_end_at'))}")
    if text(round_info.get("general_sale_date")):
        parts.append(f"Sale {text(round_info.get('general_sale_date'))}")
    trade_start, trade_end = text(round_info.get("trade_start_at")), text(round_info.get("trade_end_at"))
    if trade_start and trade_end:
        parts.append(f"Resale {trade_start} – {trade_end}")
    elif trade_start:
        parts.append(f"Resale from {trade_start}")
    elif trade_end:
        parts.append(f"Resale by {trade_end}")
    return " · ".join(parts)


def venue_label(event: dict[str, object]) -> str:
    """A short, honest venue string for an event or artist show.

    The raw ``venues`` list is empty for many tour listings (a multi-city tour
    names no single venue), which read as broken in the apps. Serve the real
    venues when known, name the multi-city case for a tour, otherwise a neutral
    dash. Shared by the web UI and the JSON API so both stay consistent.
    """
    venues = [clean_text(str(value)) for value in event.get("venues", []) if clean_text(str(value))]
    if venues:
        return "; ".join(venues[:3])
    title = clean_text(str(event.get("title") or ""))
    if re.search(r"\bTOUR\b|ツアー|\d+\s*-?\s*CITY", title, flags=re.IGNORECASE):
        return "Multiple cities"
    return "—"


def event_match_reasons(event: dict[str, object]) -> list[str]:
    reasons: list[str] = []
    keyword = clean_text(str(event.get("keyword") or ""))
    title = clean_text(str(event.get("title") or ""))
    summary = clean_text(str(event.get("summary") or ""))
    dates = [clean_text(str(value)) for value in event.get("event_dates", []) if clean_text(str(value))]
    venues = [clean_text(str(value)) for value in event.get("venues", []) if clean_text(str(value))]
    sources = event.get("manual_sources", [])
    rounds = event.get("rounds", [])

    haystack = " ".join((title, summary, " ".join(dates), " ".join(venues))).lower()
    if keyword and keyword.lower() in haystack:
        reasons.append(f"keyword match: {keyword}")
    elif keyword:
        reasons.append(f"tracked keyword: {keyword}")
    if dates:
        reasons.append(f"date clue: {dates[0]}")
    if venues:
        reasons.append(f"venue clue: {venues[0]}")
    if isinstance(sources, list) and sources:
        public_count = sum(1 for source in sources if isinstance(source, dict) and not source.get("private_note"))
        private_count = sum(1 for source in sources if isinstance(source, dict) and source.get("private_note"))
        if public_count:
            reasons.append(f"manual public source: {public_count}")
        if private_count:
            reasons.append(f"private source note: {private_count}")
    if isinstance(rounds, list) and rounds:
        best_confidence = max((int(round_info.get("confidence") or 0) for round_info in rounds if isinstance(round_info, dict)), default=0)
        platforms = sorted({str(round_info.get("platform") or "") for round_info in rounds if isinstance(round_info, dict) and round_info.get("platform")})
        urgent = [str(round_info.get("status")) for round_info in rounds if isinstance(round_info, dict) and round_info.get("status") in UPCOMING_STATUS_ORDER]
        if platforms:
            reasons.append(f"ticket platforms: {', '.join(platforms[:3])}")
        if best_confidence:
            reasons.append(f"source confidence: {best_confidence}")
        if urgent:
            reasons.append(f"ticket status: {urgent[0]}")
    if not reasons:
        reasons.append("saved local event")
    return reasons


def event_has_concrete_schedule(event: dict[str, object]) -> bool:
    if any(clean_text(str(value)) for value in event.get("event_dates", [])):
        return True
    schedule_fields = (
        "application_start_at", "application_end_at", "results_date",
        "payment_end_at", "general_sale_date", "trade_start_at", "trade_end_at",
    )
    return any(
        clean_text(str(round_info.get(field) or ""))
        for round_info in event.get("rounds", [])
        if isinstance(round_info, dict)
        for field in schedule_fields
    )


def event_is_recommendable(event: dict[str, object], *, source: bool = False) -> bool:
    return bool(
        not event.get("watch_muted")
        and (not source or event.get("watch_kind") == WATCH_KIND_EVENT)
        and is_public_fetch_url(event.get("official_url"))
        and event_has_concrete_schedule(event)
    )


def normalized_fact_map(values: object) -> dict[str, str]:
    if not isinstance(values, list):
        return {}
    return {
        clean_text(str(value)).casefold(): clean_text(str(value))
        for value in values
        if clean_text(str(value))
    }


def recommendation_reasons(source: dict[str, object], candidate: dict[str, object]) -> tuple[int, list[str]]:
    score = 0
    reasons: list[str] = []
    for field, label, weight in (
        ("organizers", "Shared organizer", 4),
        ("lineup", "Shared performer", 3),
        ("venues", "Shared venue", 2),
    ):
        source_values = normalized_fact_map(source.get(field))
        candidate_values = normalized_fact_map(candidate.get(field))
        shared = sorted(source_values.keys() & candidate_values.keys())
        if shared:
            score += weight * len(shared)
            reasons.append(f"{label}: {source_values[shared[0]]}")
    source_keyword = clean_text(str(source.get("keyword") or "")).casefold()
    candidate_keyword = clean_text(str(candidate.get("keyword") or "")).casefold()
    if source_keyword and source_keyword == candidate_keyword:
        score += 2
        reasons.append(f"Same tracked event: {source.get('keyword')}")
    return score, reasons


def attach_related_event_recommendations(events: list[dict[str, object]], limit: int = 3) -> None:
    """Attach explainable recommendations without external discovery or account crossover."""
    for source in events:
        ranked: list[tuple[int, str, dict[str, object], list[str]]] = []
        if event_is_recommendable(source, source=True):
            for candidate in events:
                if candidate.get("id") == source.get("id") or not event_is_recommendable(candidate):
                    continue
                score, reasons = recommendation_reasons(source, candidate)
                if score:
                    ranked.append((score, str(candidate.get("updated_at") or ""), candidate, reasons))
        ranked.sort(key=lambda item: (item[0], item[1]), reverse=True)
        source["related_events"] = [
            {
                "id": candidate.get("id"),
                "title": candidate.get("title"),
                "official_url": candidate.get("official_url"),
                "event_date": next(iter(candidate.get("event_dates", [])), ""),
                "venue_label": candidate.get("venue_label"),
                "status_label": candidate.get("status_label"),
                "recommendation_reasons": reasons[:3],
            }
            for _, _, candidate, reasons in ranked[:limit]
        ]


def round_latest_date_ordinal(round_info: dict[str, object]) -> int:
    dates = [
        parse_iso_date(str(round_info.get(field) or ""))
        for field in (
            "application_start_at",
            "application_end_at",
            "results_date",
            "general_sale_date",
            "payment_end_at",
            "trade_start_at",
            "trade_end_at",
        )
    ]
    valid_dates = [date for date in dates if date]
    return max(valid_dates).toordinal() if valid_dates else 0


def recent_events(
    db_path: str,
    limit: int = 50,
    include_muted_sources: bool = False,
    include_muted_watches: bool = False,
    user_id: int | None = None,
    source_user_id: int | None = None,
) -> list[dict[str, object]]:
    with connect(db_path) as connection:
        init_db(connection)
        clauses: list[str] = []
        params: list[object] = []
        # user_id None = unscoped CLI/shared workspace; user_id 0 = anonymous
        # local API rows; positive ids limit to the user's subscribed watches.
        join = ""
        if user_id is not None and user_id > 0:
            join = "JOIN user_watches uw ON uw.watch_id = w.id"
            clauses.append("uw.user_id = ?")
            params.append(user_id)
        elif user_id is not None:
            clauses.append("w.local_visible = 1")
        if not include_muted_watches:
            if user_id is None or user_id > 0:
                clauses.append("w.muted = 0")
            if user_id is not None and user_id > 0:
                clauses.append("uw.muted = 0")
            elif user_id is not None:
                clauses.append("w.local_muted = 0")
        where = f"WHERE {' AND '.join(clauses)}" if clauses else ""
        params.append(limit)
        rows = connection.execute(
            f"""
            SELECT e.id, w.id, w.keyword,
                   {"COALESCE(uw.kind, w.kind)" if user_id is not None and user_id > 0 else "w.kind"},
                   e.canonical_title, e.official_url, e.summary,
                   e.event_dates_json, e.venues_json, e.ticket_rules_json, e.ticket_prices_json,
                   e.organizers_json, e.lineup_json, e.status, e.updated_at,
                   {"(w.muted != 0 OR uw.muted != 0)" if user_id is not None and user_id > 0 else "w.local_muted" if user_id is not None else "w.muted"}
            FROM events e
            JOIN watched_keywords w ON w.id = e.watch_id
            {join}
            {where}
            ORDER BY e.updated_at DESC
            LIMIT ?
            """,
            params,
        ).fetchall()
        events: list[dict[str, object]] = []
        for row in rows:
            source_muted_clause = "" if include_muted_sources else " AND muted = 0"
            source_owner_clause = ""
            source_params: list[object] = [row[1]]
            if source_user_id is not None and source_user_id > 0:
                source_owner_clause = " AND (user_id = ? OR (user_id = 0 AND private_note = 0))"
                source_params.append(source_user_id)
            elif source_user_id is not None:
                source_owner_clause = " AND user_id = 0"
            manual_sources = connection.execute(
                f"""
                SELECT id, user_id, watch_id, url, label, platform, confidence, private_note, muted
                FROM watch_sources
                WHERE watch_id = ?{source_muted_clause}{source_owner_clause}
                ORDER BY id
                """,
                tuple(source_params),
            ).fetchall()
            rounds = connection.execute(
                """
                SELECT name, platform, url, application_start_at, application_end_at,
                       results_date, general_sale_date, payment_end_at, trade_start_at, trade_end_at,
                       status, confidence, round_type, membership_required, evidence, round_key
                FROM ticket_rounds
                WHERE event_id = ?
                ORDER BY platform, round_number, name
                """,
                (row[0],),
            ).fetchall()
            ticket_links = connection.execute(
                """
                SELECT label, url, platform, confidence, provenance
                FROM sources
                WHERE event_id = ?
                ORDER BY confidence DESC, label
                """,
                (row[0],),
            ).fetchall()
            round_items = [
                {
                    "name": ticket[0],
                    "platform": ticket[1],
                    "platform_label": platform_label(ticket[1]),
                    "url": ticket[2],
                    "application_start_at": ticket[3],
                    "application_end_at": ticket[4],
                    "results_date": ticket[5],
                    "general_sale_date": ticket[6],
                    "payment_end_at": ticket[7],
                    "trade_start_at": ticket[8],
                    "trade_end_at": ticket[9],
                    "status": ticket[10],
                    "status_label": human_status(ticket[10]),
                    "confidence": ticket[11],
                    "round_type": ticket[12],
                    "round_type_label": round_type_label(ticket[12]),
                    "membership_required": ticket[13],
                    "membership_label": membership_label(ticket[13]),
                    "evidence": ticket[14],
                    "round_key": ticket[15],
                }
                for ticket in rounds
                if not is_noisy_url(ticket[2])
            ]
            for round_item in round_items:
                round_item["schedule_label"] = round_schedule_label(round_item)
            round_items.sort(
                key=lambda ticket: (
                    -round_latest_date_ordinal(ticket),
                    str(ticket.get("platform") or ""),
                    str(ticket.get("name") or ""),
                )
            )
            event = {
                    "id": row[0],
                    "watch_id": row[1],
                    "keyword": row[2],
                    "watch_kind": row[3],
                    "title": row[4],
                    "official_url": row[5],
                    "summary": row[6],
                    "event_dates": json.loads(row[7] or "[]"),
                    "venues": json.loads(row[8] or "[]"),
                    "ticket_rules": json.loads(row[9] or "[]"),
                    "ticket_prices": json.loads(row[10] or "[]"),
                    "organizers": json.loads(row[11] or "[]"),
                    "lineup": json.loads(row[12] or "[]"),
                    "status": row[13],
                    "status_label": human_event_status(row[13]),
                    "updated_at": row[14],
                    "watch_muted": bool(row[15]),
                    "ticket_links": [
                        {
                            "label": link[0],
                            "url": link[1],
                            "platform": link[2],
                            "confidence": link[3],
                            "provenance": link[4],
                        }
                        for link in ticket_links
                        if is_actionable_ticket_link(str(link[1]), str(link[0] or ""))
                    ],
                    "manual_sources": [dataclasses.asdict(watch_source_from_row(source)) for source in manual_sources],
                    "rounds": round_items,
                }
            event["venue_label"] = venue_label(event)
            event["event_locations"] = [
                {"location": city or venue, "city": city, "venue": venue, "date": date}
                for city, venue, date in tour_stops(
                    [clean_text(str(value)) for value in event.get("venues", []) if clean_text(str(value))],
                    [clean_text(str(value)) for value in event.get("event_dates", []) if clean_text(str(value))],
                )
                if city or venue
            ]
            event["match_reasons"] = event_match_reasons(event)
            events.append(event)
        attach_related_event_recommendations(events)
        return events


def upcoming_relevant_date(round_info: dict[str, object]) -> str:
    status = str(round_info.get("status") or "unknown")
    if status in {"closing_soon", "open", "upcoming"}:
        return str(round_info.get("application_end_at") or round_info.get("application_start_at") or "")
    if status == "results_today":
        return str(round_info.get("results_date") or "")
    if status == "payment_due":
        return str(round_info.get("payment_end_at") or "")
    if status == "general_sale_soon":
        return str(round_info.get("general_sale_date") or "")
    return str(
        round_info.get("application_start_at")
        or round_info.get("application_end_at")
        or round_info.get("results_date")
        or round_info.get("payment_end_at")
        or round_info.get("general_sale_date")
        or ""
    )


def upcoming_priority_rows(
    db_path: str, limit: int = 50, include_muted_watches: bool = False, user_id: int | None = None
) -> list[dict[str, object]]:
    rows: list[dict[str, object]] = []
    for event in recent_events(db_path, limit=500, include_muted_watches=include_muted_watches, user_id=user_id):
        if event.get("watch_kind") != WATCH_KIND_EVENT:
            continue
        for round_info in event.get("rounds", []):
            if not isinstance(round_info, dict):
                continue
            status = str(round_info.get("status") or "unknown")
            if status not in UPCOMING_STATUS_ORDER or status in {"closed", "unknown"}:
                continue
            relevant_date = upcoming_relevant_date(round_info)
            rows.append(
                {
                    "event_id": event.get("id"),
                    "event_title": event.get("title"),
                    "watch_id": event.get("watch_id"),
                    "watch_kind": event.get("watch_kind"),
                    "keyword": event.get("keyword"),
                    "platform": round_info.get("platform"),
                    "round_name": round_info.get("name"),
                    "status": status,
                    "status_label": human_status(status),
                    "relevant_date": relevant_date,
                    "url": round_info.get("url"),
                    "match_reasons": event.get("match_reasons", []),
                }
            )
    rows.sort(
        key=lambda row: (
            UPCOMING_STATUS_ORDER.get(str(row.get("status") or "unknown"), 99),
            str(row.get("relevant_date") or "9999-12-31"),
            str(row.get("event_title") or ""),
        )
    )
    return rows[:limit]


def recent_alerts(db_path: str, limit: int = 50, user_id: int | None = None) -> list[dict[str, object]]:
    if limit <= 0:
        return []
    with connect(db_path) as connection:
        init_db(connection)
        # user_id None returns the shared CLI workspace; user_id 0 returns only
        # anonymous/local API rows; positive ids scope to active user watches.
        join = ""
        where = ""
        params: list[object] = []
        if user_id is not None and user_id > 0:
            join = "JOIN user_watches uw ON uw.watch_id = w.id"
            where = "WHERE uw.user_id = ? AND uw.muted = 0 AND w.muted = 0"
            params.append(user_id)
        elif user_id is not None:
            where = "WHERE w.local_visible = 1 AND w.local_muted = 0"
        account_scoped = user_id is not None and user_id > 0
        alert_preferences_sql = "COALESCE(uw.alert_preferences, w.alert_preferences)" if account_scoped else "w.alert_preferences"
        regions_sql = "COALESCE(uw.preferred_regions, w.preferred_regions)" if account_scoped else "w.preferred_regions"
        venues_sql = "COALESCE(uw.preferred_venues, w.preferred_venues)" if account_scoped else "w.preferred_venues"
        limit_sql = "" if account_scoped else "LIMIT ?"
        if not account_scoped:
            params.append(limit)
        rows = connection.execute(
            f"""
            SELECT a.id, a.event_id, a.alert_type, a.payload_json, a.created_at,
                   e.canonical_title, w.id, w.keyword,
                   {"COALESCE(uw.kind, w.kind)" if account_scoped else "w.kind"},
                   w.muted, {alert_preferences_sql}, {regions_sql}, {venues_sql},
                   e.event_dates_json, e.venues_json, e.summary
            FROM alert_log a
            LEFT JOIN events e ON e.id = a.event_id
            LEFT JOIN watched_keywords w ON w.id = e.watch_id
            {join}
            {where}
            ORDER BY a.created_at DESC, a.id DESC
            {limit_sql}
            """,
            params,
        )
        alerts: list[dict[str, object]] = []
        for (
            alert_id, event_id, alert_type, payload_json, created_at, event_title,
            watch_id, keyword, kind, muted, alert_preferences, preferred_regions,
            preferred_venues, event_dates_json, venues_json, summary,
        ) in rows:
            if account_scoped:
                allowed = {
                    clean_text(value).lower()
                    for value in str(alert_preferences or DEFAULT_ALERT_PREFERENCES).split(",")
                    if clean_text(value)
                }
                if str(alert_type or "").lower() not in allowed:
                    continue
                location_filters = [
                    clean_text(value).lower()
                    for text in (preferred_regions, preferred_venues)
                    for value in str(text or "").split(",")
                    if clean_text(value)
                ]
                if location_filters:
                    haystack = " ".join(
                        (str(event_dates_json or ""), str(venues_json or ""), str(summary or ""))
                    ).lower()
                    if not any(value in haystack for value in location_filters):
                        continue
            payload = json.loads(payload_json)
            payload["alert_id"] = alert_id
            payload["event_id"] = event_id
            payload["created_at"] = created_at
            payload["alert_type"] = alert_type
            payload["type_label"] = human_alert_type(alert_type)
            payload["event_title"] = event_title
            payload["watch_id"] = watch_id
            payload["watch_keyword"] = keyword
            payload["watch_kind"] = kind
            payload["watch_muted"] = bool(muted) if muted is not None else None
            alerts.append(payload)
            if len(alerts) >= limit:
                break
        return alerts


def ics_escape(value: object) -> str:
    text = str(value or "")
    return text.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\n", "\\n")


def ics_date(value: str | None) -> str | None:
    parsed = parse_iso_date(value)
    return parsed.strftime("%Y%m%d") if parsed else None


def ics_dtstamp(generated_at: dt.datetime | None = None) -> str:
    stamp = generated_at or dt.datetime.now(dt.timezone.utc)
    if stamp.tzinfo is None:
        stamp = stamp.replace(tzinfo=dt.timezone.utc)
    return stamp.astimezone(dt.timezone.utc).strftime("%Y%m%dT%H%M%SZ")


def timeline_calendar_entries(
    db_path: str,
    include_muted_watches: bool = False,
    user_id: int | None = None,
) -> list[dict[str, str]]:
    entries: list[dict[str, str]] = []
    for event in recent_events(db_path, limit=500, include_muted_watches=include_muted_watches, user_id=user_id):
        if event.get("watch_kind") != WATCH_KIND_EVENT:
            continue
        event_id = str(event.get("id") or "")
        title = str(event.get("title") or event.get("keyword") or "Tracked event")
        official_url = str(event.get("official_url") or "")
        for index, round_info in enumerate(event.get("rounds", [])):
            if not isinstance(round_info, dict):
                continue
            round_name = str(round_info.get("name") or "Ticket round")
            platform = str(round_info.get("platform") or "ticket")
            url = str(round_info.get("url") or official_url)
            label = f"{title} - {round_name}"
            application_start_text = str(round_info.get("application_start_at") or "")
            application_start = parse_iso_date(application_start_text)
            application_end = parse_iso_date(str(round_info.get("application_end_at") or ""))
            if application_start:
                entries.append(
                    {
                        "uid": stable_hash(f"{event_id}|{index}|application|{platform}|{round_name}|{application_start_text}"),
                        "summary": f"Lottery application: {label}",
                        "dtstart": application_start.strftime("%Y%m%d"),
                        "dtend": ((application_end or application_start) + dt.timedelta(days=1)).strftime("%Y%m%d"),
                        "description": f"Platform: {platform}\nStatus: {round_info.get('status') or 'unknown'}",
                        "url": url,
                    }
                )
            for field, prefix in (
                ("results_date", "Lottery results"),
                ("payment_end_at", "Payment due"),
                ("general_sale_date", "General sale"),
            ):
                parsed_date = parse_iso_date(str(round_info.get(field) or ""))
                if not parsed_date:
                    continue
                date_value = parsed_date.strftime("%Y%m%d")
                entries.append(
                    {
                        "uid": stable_hash(f"{event_id}|{index}|{field}|{platform}|{round_name}|{date_value}"),
                        "summary": f"{prefix}: {label}",
                        "dtstart": date_value,
                        "dtend": (parsed_date + dt.timedelta(days=1)).strftime("%Y%m%d"),
                        "description": f"Platform: {platform}\nStatus: {round_info.get('status') or 'unknown'}",
                        "url": url,
                    }
                )
    return entries


def render_calendar_ics(
    db_path: str,
    generated_at: dt.datetime | None = None,
    include_muted_watches: bool = False,
    user_id: int | None = None,
) -> str:
    stamp = ics_dtstamp(generated_at)
    lines = [
        "BEGIN:VCALENDAR",
        "VERSION:2.0",
        "PRODID:-//chusennote//ticket timeline//EN",
        "CALSCALE:GREGORIAN",
        "METHOD:PUBLISH",
        "X-WR-CALNAME:chusennote ticket timeline",
    ]
    for entry in timeline_calendar_entries(db_path, include_muted_watches=include_muted_watches, user_id=user_id):
        lines.extend(
            [
                "BEGIN:VEVENT",
                f"UID:{entry['uid']}@chusennote.local",
                f"DTSTAMP:{stamp}",
                f"SUMMARY:{ics_escape(entry['summary'])}",
                f"DTSTART;VALUE=DATE:{entry['dtstart']}",
                f"DTEND;VALUE=DATE:{entry['dtend']}",
                f"DESCRIPTION:{ics_escape(entry['description'])}",
            ]
        )
        if entry.get("url"):
            lines.append(f"URL:{ics_escape(entry['url'])}")
        lines.append("END:VEVENT")
    lines.append("END:VCALENDAR")
    return "\r\n".join(lines) + "\r\n"


def api_health(db_path: str) -> dict[str, object]:
    with connect(db_path) as connection:
        init_db(connection)
        if connection_dialect(connection) == "postgres":
            schema_version = DB_SCHEMA_VERSION
        else:
            schema_version = connection.execute("PRAGMA user_version").fetchone()[0]
        artists = connection.execute(
            "SELECT COUNT(*) FROM watched_keywords WHERE muted = 0 AND kind = ?",
            (WATCH_KIND_ARTIST,),
        ).fetchone()[0]
        tracked_events = connection.execute(
            "SELECT COUNT(*) FROM watched_keywords WHERE muted = 0 AND kind = ?",
            (WATCH_KIND_EVENT,),
        ).fetchone()[0]
        saved_events = connection.execute("SELECT COUNT(*) FROM events").fetchone()[0]
        sources = connection.execute(
            """
            SELECT COUNT(*)
            FROM watch_sources s
            JOIN watched_keywords w ON w.id = s.watch_id
            WHERE s.muted = 0 AND w.muted = 0
            """
        ).fetchone()[0]
        alerts = connection.execute("SELECT COUNT(*) FROM alert_log").fetchone()[0]
    return {
        "app": "chusennote",
        "version": APP_VERSION,
        "build": APP_BUILD,
        "status": "ok",
        "schema_version": schema_version,
        "db_path": database_health_label(resolve_target(db_path)),
        "tracked_artists": artists,
        "tracked_events": tracked_events,
        "saved_events": saved_events,
        "manual_sources": sources,
        "alerts": alerts,
    }


def event_detail(db_path: str, event_id: int, user_id: int | None = None) -> dict[str, object] | None:
    for event in recent_events(
        db_path,
        limit=500,
        include_muted_sources=True,
        include_muted_watches=True,
        user_id=user_id,
        source_user_id=user_id,
    ):
        if int(event["id"]) == event_id:
            return event
    return None
