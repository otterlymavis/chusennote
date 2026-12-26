"""pytest plugin: record inputs/outputs of chusennote's pure extraction functions.

Run from the repo root:
  PYTHONPATH=<this dir> python3 -m pytest -q -p golden_recorder tests
Writes golden_cases.json next to this file.
"""
import dataclasses
import datetime as dt
import functools
import json
import os
import sys

RECORDED = {}
LIMIT_PER_FUNCTION = 400
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "golden_cases.json")

# function name -> how to serialize args
FUNCTIONS = [
    "parse_page",
    "parse_discovery_document",
    "extract_event_dates",
    "extract_venues",
    "extract_organizers",
    "extract_lineup",
    "extract_ticket_rule_items",
    "extract_ticket_price_items",
    "extract_ticket_links",
    "extract_ticket_rounds",
    "extract_ticket_rounds_for_page",
    "build_event_info",
    "extract_tour_dates",
    "tour_venue_from_window",
    "clear_performance_window_rounds",
    "dedupe_ticket_rounds",
    "normalize_ticket_round",
    "compute_ticket_status",
    "normalize_date",
    "keyword_matches_text",
    "keyword_overlap",
    "official_score",
    "choose_official_results",
    "page_matches_keyword",
    "ticket_round_key",
    "round_schedule_label",
    "venue_label",
    "detect_round_location",
    "decode_bing_url",
    "is_public_fetch_url",
    "is_actionable_ticket_link",
    "parse_round_number",
    "stable_hash",
    "lifecycle_alerts_for_round",
    "subscription_occasions",
    "parse_pia_listings",
    "parse_pia_venues",
    "pia_round_name",
    "pia_sale_round",
    "pia_event_summary",
    "pia_matching_events",
    "pia_event_key",
    "pia_keyword_matches",
    "pia_event_codes",
    "pia_listed_codes",
    "platform_label",
    "parse_cn_listings",
    "cn_quote",
    "cn_next_date",
    "cn_sale_round",
    "cn_event_summary",
    "cn_event_code",
    "cn_matching_events",
    "cn_sale_date",
    "cn_page_rounds",
]


def to_json(value):
    if dataclasses.is_dataclass(value) and not isinstance(value, type):
        out = {"__type": type(value).__name__}
        for field in dataclasses.fields(value):
            out[field.name] = to_json(getattr(value, field.name))
        return out
    if isinstance(value, (list, tuple)):
        return [to_json(item) for item in value]
    if isinstance(value, dict):
        return {str(key): to_json(item) for key, item in value.items()}
    if isinstance(value, (dt.date, dt.datetime)):
        return {"__type": "date", "value": value.isoformat()}
    if isinstance(value, (set, frozenset)):
        return sorted((to_json(item) for item in value), key=lambda v: json.dumps(v, sort_keys=True))
    if value is None or isinstance(value, (str, int, float, bool)):
        return value
    return {"__type": "unserializable", "repr": repr(value)[:200]}


def wrap(name, original):
    @functools.wraps(original)
    def recorder(*args, **kwargs):
        result = original(*args, **kwargs)
        bucket = RECORDED.setdefault(name, {})
        if len(bucket) < LIMIT_PER_FUNCTION:
            try:
                case = {
                    "args": to_json(list(args)),
                    "kwargs": to_json(kwargs),
                    "today": dt.date.today().isoformat(),
                    "result": to_json(result),
                }
                key = json.dumps([case["args"], case["kwargs"]], sort_keys=True, ensure_ascii=False)
                if key not in bucket and len(key) < 400_000:
                    bucket[key] = case
            except Exception as error:  # never break the test run
                print(f"golden: could not record {name}: {error}", file=sys.stderr)
        return result

    recorder.__golden_original__ = original
    return recorder


def pytest_configure(config):
    sys.path.insert(0, os.getcwd())
    import lottery_monitor  # noqa: F401  (imports the whole package)

    modules = [
        module
        for module_name, module in list(sys.modules.items())
        if module is not None and (module_name.startswith("chusennote") or module_name == "lottery_monitor")
    ]
    for name in FUNCTIONS:
        original = None
        for module in modules:
            candidate = getattr(module, name, None)
            if callable(candidate) and not hasattr(candidate, "__golden_original__"):
                original = candidate
                break
        if original is None:
            print(f"golden: {name} not found", file=sys.stderr)
            continue
        wrapped = wrap(name, original)
        for module in modules:
            if getattr(module, name, None) is original:
                setattr(module, name, wrapped)


def pytest_unconfigure(config):
    payload = {name: list(cases.values()) for name, cases in sorted(RECORDED.items())}
    with open(OUT, "w", encoding="utf-8") as handle:
        json.dump(payload, handle, ensure_ascii=False, separators=(",", ":"))
    counts = {name: len(cases) for name, cases in payload.items()}
    print(f"\ngolden: wrote {OUT}: {counts}", file=sys.stderr)
