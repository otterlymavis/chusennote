"""CN Playguide search: listing parsing, lottery rounds, and where they are used.

The listing below follows the markup of CN Playguide's search result page
(``/evt/cttop.aspx?pgt=Search``), with made-up events.
"""

import datetime as dt

import pytest

import lottery_monitor as lm
from chusennote import cnplayguide as cn


def row(index, code, title, status, icon, dates, venue):
    return f"""
 <tr><td><table class="fm" id="CategoryListDataGridTable1"><tr><td><div class="ichiran">
 <table id="CategoryListDataGridTable2" class="name"><tr>
 <td width="30"><img src="../img/blk_rb2x2.gif" /></td>
 <td class="fmb" width="600">
 <a id="SearchResult_CategoryListDataGrid__ctl{index}_CategoryListDataGridkouenNameHyperLink" href="evtdtl.aspx?ecd={code}">{title}</a>
 </td>
 <td class="fm"><span class="uketukejoukyou">{status}</span></td>
 <td class="fm"><span class="HatubaiIcon"><p class='acceptingIcon'>{icon}</p></span></td>
 </tr></table>
 <table id="CategoryListDataGridTable3"><tr><td></td>
 <td class="fm"><span id="SearchResult_CategoryListDataGrid__ctl{index}_CategoryListDataGridjouenDateLabel">{dates}</span></td>
 <td class="fm"><span id="SearchResult_CategoryListDataGrid__ctl{index}_CategoryListDataGridkaijoNameLabel">会場名－{venue}</span></td>
 </tr></table></div></td></tr></table></td></tr>"""


CN_LISTING = "<html><body><table>" + "".join(
    [
        row(2, "CNW00001", "ミュージカル『星の劇場』", "1/12(火) 23:59まで先行抽選予約受付中", "受付中", "2/10（水）～2/28（日）", "博多星の劇場"),
        row(3, "CNW00002", "ミュージカル『星の劇場』［追加公演］", "2/1(月) 10:00まで２次先行抽選予約受付中", "受付中", "3/4（木）～3/4（木）", "博多星の劇場"),
        row(4, "DTC00003", "月夜のコンサート２０２７", "公演の3日前 18:00まで一般発売（即時発券）受付中", "受付中", "3/4（木）～3/4（木）", "月夜ホール"),
        row(5, "DTC00004", "雪の祭典 &amp; ステージ", "受付は終了しました。", "予定枚数終了", "1/31（日）～1/31（日）", "雪のホール"),
        row(6, "DTC00005", "星の劇場 先着", "1/20(水) 10:00まで先着予約受付中", "受付中", "2/10（水）～2/10（水）", "博多星の劇場"),
    ]
) + "</table></body></html>"

TODAY = dt.date(2026, 12, 25)


def serve_listing(monkeypatch, listing=CN_LISTING, calls=None):
    def fake_request_html(url, params=None):
        if calls is not None:
            calls.append(url)
        return listing

    monkeypatch.setattr(cn, "request_html", fake_request_html)


def test_parse_cn_listings_reads_each_event():
    events = cn.parse_cn_listings(CN_LISTING)
    assert [event.title for event in events] == [
        "ミュージカル『星の劇場』",
        "ミュージカル『星の劇場』［追加公演］",
        "月夜のコンサート２０２７",
        "雪の祭典 & ステージ",
        "星の劇場 先着",
    ]
    first = events[0]
    assert first.url == "https://www.cnplayguide.com/evt/evtdtl.aspx?ecd=CNW00001"
    assert first.status == "1/12(火) 23:59まで先行抽選予約受付中"
    assert first.state == "受付中"
    assert first.dates == "2/10（水）～2/28（日）"
    assert first.venue == "博多星の劇場"
    assert events[3].state == "予定枚数終了"


def test_cn_rounds_are_open_lotteries_closing_on_the_next_such_day():
    rounds = cn.cn_event_rounds(cn.parse_cn_listings(CN_LISTING), TODAY)
    assert [(ticket.name, ticket.application_end_at) for ticket in rounds] == [
        ("先行抽選予約", "2027-01-12"),
        ("２次先行抽選予約", "2027-02-01"),
    ]
    first, second = rounds
    assert first.application_start_at is None
    assert (first.source, first.platform, first.confidence, first.round_type) == ("cnplayguide", "cnplayguide", 80, "platform")
    assert first.evidence == "1/12(火) 23:59まで先行抽選予約受付中"
    assert second.round_number == 2
    assert lm.platform_label(first.platform) == "CNプレイガイド"


def test_cn_close_dates_later_this_year_keep_this_year():
    event = cn.parse_cn_listings(CN_LISTING)[0]
    assert cn.cn_sale_round(event, dt.date(2026, 1, 5)).application_end_at == "2026-01-12"
    assert cn.cn_sale_round(event, dt.date(2026, 1, 12)).application_end_at == "2026-01-12"
    assert cn.cn_sale_round(event, dt.date(2026, 1, 13)).application_end_at == "2027-01-12"


def test_cn_next_date_skips_a_missing_leap_day():
    # Only this year and next are tried: neither 2026 nor 2027 has a Feb 29.
    assert cn.cn_next_date(2, 29, dt.date(2026, 12, 25)) is None
    assert cn.cn_next_date(2, 29, dt.date(2027, 3, 1)) == "2028-02-29"
    assert cn.cn_next_date(13, 1, TODAY) is None


def test_cn_quote_encodes_windows_31j_and_drops_what_it_lacks():
    assert cn.cn_quote("劇団四季") == "%8C%80%92c%8El%8BG"
    assert cn.cn_quote("ミュージカル①😀") == "%83~%83%85%81%5B%83W%83J%83%8B%87%40"
    assert cn.cn_quote("ABC 2027") == "ABC%202027"
    assert cn.cn_search_url("星") == "https://www.cnplayguide.com/evt/cttop.aspx?pgt=Search&Keyword=%90%AF&rNum=1"


def test_search_cn_reads_the_listing_and_is_empty_when_unreachable(monkeypatch):
    assert cn.search_cn("星の劇場") == []
    assert cn.search_cn("😀") == []
    calls = []
    serve_listing(monkeypatch, calls=calls)
    assert len(cn.search_cn("  星の劇場  ")) == 5
    assert calls == [cn.cn_search_url("星の劇場")]


def test_cn_event_code():
    assert cn.cn_event_code("https://www.cnplayguide.com/evt/evtdtl.aspx?ecd=cnw00001") == "CNW00001"
    assert cn.cn_event_code("http://cnplayguide.com/evt/evtdtl.aspx?ecd=DTC1&x=1") == "DTC1"
    assert cn.cn_event_code("https://www.cnplayguide.com/evt/cttop.aspx?pgt=Search") is None
    assert cn.cn_event_code("https://example.com/evtdtl.aspx?ecd=DTC1") is None


def test_search_events_shares_the_list_between_pia_and_cn(monkeypatch):
    serve_listing(monkeypatch)
    web = [lm.SearchResult(f"星の劇場 {n}", f"https://star{n}.example/", "") for n in range(6)]
    monkeypatch.setattr(lm.search, "search_web", lambda keyword, limit=8: web[:limit])
    results = lm.search_events("星の劇場", limit=6)
    assert [result.url for result in results] == [
        "https://star0.example/",
        "https://star1.example/",
        "https://star2.example/",
        "https://www.cnplayguide.com/evt/evtdtl.aspx?ecd=CNW00001",
        "https://www.cnplayguide.com/evt/evtdtl.aspx?ecd=CNW00002",
        "https://www.cnplayguide.com/evt/evtdtl.aspx?ecd=DTC00005",
    ]
    assert results[3].snippet == "CNプレイガイド · 1/12(火) 23:59まで先行抽選予約受付中 · 2/10（水）～2/28（日） · 博多星の劇場"


def test_search_events_answers_from_cn_when_web_search_fails(monkeypatch):
    serve_listing(monkeypatch)

    def blocked(keyword, limit=8):
        raise OSError("search engine refused")

    monkeypatch.setattr(lm.search, "search_web", blocked)
    assert [result.title for result in lm.search_events("月夜のコンサート")] == ["月夜のコンサート２０２７"]


def test_keyword_watch_gets_cn_lotteries_and_links(monkeypatch):
    serve_listing(monkeypatch)

    def refused(keyword, limit=8):
        raise OSError("search engine refused")

    monkeypatch.setattr(lm.pipeline, "search_web", refused)
    monkeypatch.setattr(cn, "cn_today", lambda: TODAY)
    blocks = lm.build_blocks("星の劇場")
    links = [link.url for link in blocks.general_info.ticket_links if lm.cn_event_code(link.url)]
    assert links == [
        "https://www.cnplayguide.com/evt/evtdtl.aspx?ecd=CNW00001",
        "https://www.cnplayguide.com/evt/evtdtl.aspx?ecd=CNW00002",
        "https://www.cnplayguide.com/evt/evtdtl.aspx?ecd=DTC00005",
    ]
    assert sorted(ticket.name for ticket in blocks.ticket_info if ticket.source == "cnplayguide") == [
        "先行抽選予約",
        "２次先行抽選予約",
    ]


def test_watching_a_cn_event_page_uses_its_listing(monkeypatch):
    serve_listing(monkeypatch)
    url = "https://www.cnplayguide.com/evt/evtdtl.aspx?ecd=CNW00001"
    page_html = "<html><head><title>ミュージカル『星の劇場』</title></head><body><p>先行抽選予約 2/10(水)</p></body></html>"
    monkeypatch.setattr(lm.pipeline, "fetch_page", lambda page_url: lm.parse_page(page_url, page_html))
    monkeypatch.setattr(lm.pipeline, "fetch_site_discovery_pages", lambda page, keyword, limit=4: [])
    blocks = lm.build_exact_event_blocks("ミュージカル『星の劇場』", "", url)
    cn_rounds = [ticket for ticket in blocks.ticket_info if ticket.source == "cnplayguide"]
    assert [ticket.name for ticket in cn_rounds] == ["先行抽選予約"]
    assert all(ticket.source == "cnplayguide" for ticket in blocks.ticket_info)


@pytest.mark.parametrize(
    "status",
    ["公演の3日前 18:00まで一般発売（即時発券）受付中", "受付は終了しました。", "1/20(水) 10:00まで先着予約受付中", ""],
)
def test_cn_sales_other_than_open_lotteries_add_no_round(status):
    event = cn.CnEvent("星の劇場", "https://www.cnplayguide.com/evt/evtdtl.aspx?ecd=X", status, "受付中", "", "")
    assert cn.cn_sale_round(event, TODAY) is None


def test_shift_jis_pages_decode_as_windows_31j():
    assert lm.python_charset("Shift_JIS") == "cp932"
    assert lm.python_charset("Windows-31J") == "cp932"
    assert lm.python_charset('"utf-8"') == "utf-8"
    assert lm.python_charset("euc-jp") == "euc_jp"
    assert lm.python_charset("no-such-charset") == "utf-8"
    # Characters strict Shift_JIS lacks but Windows-31J pages use.
    assert "①～".encode("cp932").decode(lm.python_charset("shift_jis")) == "①～"


def test_cn_today_is_the_date_in_japan():
    # 01:00 on 1/13 in New Zealand is still 21:00 on 1/12 in Japan.
    new_zealand = dt.timezone(dt.timedelta(hours=13))
    assert cn.cn_today(dt.datetime(2027, 1, 13, 1, 0, tzinfo=new_zealand)) == dt.date(2027, 1, 12)
    # 23:00 on 1/12 in UTC is already 1/13 in Japan.
    assert cn.cn_today(dt.datetime(2027, 1, 12, 23, 0, tzinfo=dt.timezone.utc)) == dt.date(2027, 1, 13)


def test_keyword_watch_still_reads_pages_when_a_cn_event_has_no_code(monkeypatch):
    listing = CN_LISTING.replace("evtdtl.aspx?ecd=CNW00001", "evtdtl.aspx?other=1")
    serve_listing(monkeypatch, listing)
    official_url = "https://star.example/"
    ticket_url = "https://eplus.jp/sf/detail/0000000001"
    official_html = (
        "<html><head><title>ミュージカル『星の劇場』 公式</title></head><body><h1>ミュージカル『星の劇場』</h1>"
        f'<p>公演日 2027/2/10</p><a href="{ticket_url}">イープラス</a></body></html>'
    )
    fetched = []

    def fake_fetch_page(url):
        fetched.append(url)
        if url == official_url:
            return lm.parse_page(url, official_html)
        return lm.parse_page(url, "<html><body></body></html>")

    monkeypatch.setattr(lm.pipeline, "fetch_page", fake_fetch_page)
    monkeypatch.setattr(lm.pipeline, "fetch_site_discovery_pages", lambda page, keyword, limit=4: [])
    results = [lm.SearchResult("ミュージカル『星の劇場』 公式", official_url, "公式サイト")]
    lm.build_blocks("星の劇場", search_results=results)
    assert ticket_url in fetched


def test_watching_a_cn_event_page_does_not_read_it_again_through_its_links(monkeypatch):
    serve_listing(monkeypatch)
    url = "https://www.cnplayguide.com/evt/evtdtl.aspx?ecd=CNW00001"
    page_html = (
        "<html><head><title>ミュージカル『星の劇場』</title></head><body><p>先行抽選予約 2/10(水)</p>"
        '<a href="https://www.cnplayguide.com/evt/evtdtl.aspx?ecd=CNW00001&amp;rNum=1">CNプレイガイド</a></body></html>'
    )
    fetched = []

    def fake_fetch_page(page_url):
        fetched.append(page_url)
        return lm.parse_page(page_url, page_html)

    monkeypatch.setattr(lm.pipeline, "fetch_page", fake_fetch_page)
    monkeypatch.setattr(lm.pipeline, "fetch_site_discovery_pages", lambda page, keyword, limit=4: [])
    blocks = lm.build_exact_event_blocks("ミュージカル『星の劇場』", "", url)
    assert fetched == [url]
    assert all(ticket.source == "cnplayguide" for ticket in blocks.ticket_info)
