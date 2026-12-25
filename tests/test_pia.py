"""Pia (チケットぴあ) search: listing parsing, rounds, and where they are used.

The listing below follows the markup of Pia's ``rlsInfo.do`` result fragment
(responsive layout), with made-up events.
"""

import dataclasses

import pytest

import lottery_monitor as lm
from chusennote import pia

PIA_LISTING = """
<section class="sales_list">
  <header class="sales_list_header"><p class="sales_list_count">全<strong>3</strong>件中 1 ～ 3 件を表示</p></header>
  <div class="sales_list_content">
    <section class="sales_data">
      <header class="sales_data_header">
        <h3 class="sales_data_title">
          <a href="http://t.pia.jp/pia/event/event.do?eventBundleCd=b0000001">ミュージカル「星の劇場」</a></h3>
      </header>
      <div class="event_link" itemscope itemtype="http://schema.org/Event">
        <a href="https://ticket.pia.jp/pia/ticketInformation.do?eventCd=&amp;rlsCd=&amp;lotRlsCd=11111" itemprop="url"><ul class="table_data">
          <li class="is_tags"><span><img src="//image.pia.jp/common3/images/label-precede.png" alt=""></span></li>
          <li class="is_title">ミュージカル「星の劇場」★2次受付〔東京・大阪〕</li>
          <li class="is_date"><span class="dtstart"><time itemprop="startDate" datetime="2027-02-10T00:00:00+09:00"></time> 2027/2/10(水)</span>
            ～ <span class="dtend"><time itemprop="endDate" datetime="2027-02-28T00:00:00+09:00"></time> 2027/2/28(日)</span></li>
          <li class="is_place" itemprop="location" itemscope itemtype="http://schema.org/Place"><span itemprop="name">東京都／大阪府</span>
            <span itemprop="name" style="display: none;">星の劇場ホール</span>
            <span itemprop="address" itemscope itemtype="http://schema.org/PostalAddress" style="display: none;"> <span
              itemprop="addressRegion">東京都</span></span>
            <span itemprop="name" style="display: none;">大阪星の劇場</span>
            <span itemprop="address" itemscope itemtype="http://schema.org/PostalAddress" style="display: none;"> <span
              itemprop="addressRegion">大阪府</span></span></li>
          <li class="is_status"><span class="is_red">抽選受付中</span> ～2027/1/12(火) 23:59</li>
          <li class="is_link"><span class="btn_detail">詳細へ</span></li>
        </ul></a></div>
      <div class="event_link" itemscope itemtype="http://schema.org/Event">
        <a href="https://ticket.pia.jp/pia/ticketInformation.do?eventCd=2000001&amp;rlsCd=001&amp;lotRlsCd=" itemprop="url"><ul class="table_data">
          <li class="is_title">一般発売／ミュージカル「星の劇場」</li>
          <li class="is_date"><span class="dt"><time itemprop="startDate" datetime="2027-02-10T00:00:00+09:00"></time> 2027/2/10(水)</span></li>
          <li class="is_place" itemprop="location" itemscope itemtype="http://schema.org/Place"><span itemprop="name">星の劇場ホール</span>
            (<span itemprop="address" itemscope itemtype="http://schema.org/PostalAddress"><span itemprop="addressRegion">東京都</span></span>)</li>
          <li class="is_status"><span class="is_blue">発売前</span> 2027/1/23(土) 10:00より発売</li>
        </ul></a></div>
      <div class="event_link" itemscope itemtype="http://schema.org/Event">
        <a href="https://ticket.pia.jp/pia/ticketInformation.do?eventCd=2000001&amp;rlsCd=&amp;lotRlsCd=22222" itemprop="url"><ul class="table_data">
          <li class="is_title">ミュージカル「星の劇場」★3次受付</li>
          <li class="is_status"><span class="is_blue">抽選受付前</span> 2027/1/20(水) 12:00～2027/1/25(月) 23:59</li>
        </ul></a></div>
      <div class="event_link" itemscope itemtype="http://schema.org/Event">
        <a href="https://ticket.pia.jp/pia/ticketInformation.do?eventCd=2000001&amp;rlsCd=&amp;lotRlsCd=00001" itemprop="url"><ul class="table_data">
          <li class="is_title">ミュージカル「星の劇場」★1次受付</li>
          <li class="is_status"><span class="is_gray">抽選受付終了</span></li>
        </ul></a></div>
    </section>
    <section class="sales_data">
      <header class="sales_data_header">
        <h3 class="sales_data_title">
          <a href="http://t.pia.jp/pia/event/event.do?eventCd=3000001">月夜のコンサート２０２７</a></h3>
      </header>
      <div class="event_link" itemscope itemtype="http://schema.org/Event">
        <a href="https://ticket.pia.jp/pia/ticketInformation.do?eventCd=3000001&amp;rlsCd=001&amp;lotRlsCd=" itemprop="url"><ul class="table_data">
          <li class="is_title">一般発売／月夜のコンサート２０２７</li>
          <li class="is_date"><span class="dt"><time itemprop="startDate" datetime="2027-03-04T00:00:00+09:00"></time> 2027/3/4(木)</span></li>
          <li class="is_place" itemprop="location" itemscope itemtype="http://schema.org/Place"><span itemprop="name">月夜ホール</span>
            (<span itemprop="address" itemscope itemtype="http://schema.org/PostalAddress"><span itemprop="addressRegion">愛知県</span></span>)</li>
          <li class="is_status"><span class="is_green">販売期間中</span> ～2027/3/3(水) 23:59</li>
        </ul></a></div>
    </section>
    <section class="sales_data">
      <header class="sales_data_header">
        <h3 class="sales_data_title"><a href="http://t.pia.jp/pia/event/event.do?eventCd=4000001">雪の祭典 &amp; ステージ</a></h3>
      </header>
      <div class="event_link"><a href="https://ticket.pia.jp/pia/ticketInformation.do?eventCd=4000001&amp;rlsCd=001"><ul class="table_data">
          <li class="is_title">一般発売／雪の祭典 &amp; ステージ</li>
          <li class="is_status"><span class="is_gray">予定枚数終了</span> ～2027/1/31(日) 23:59</li>
        </ul></a></div>
    </section>
  </div>
</section>
"""


def serve_listing(monkeypatch, listing=PIA_LISTING, calls=None):
    def fake_request_html(url, params=None):
        if calls is not None:
            calls.append((url, params))
        return listing

    monkeypatch.setattr(pia, "request_html", fake_request_html)


def test_parse_pia_listings_reads_events_rounds_dates_and_venues():
    events = pia.parse_pia_listings(PIA_LISTING)

    assert [event.title for event in events] == ["ミュージカル「星の劇場」", "月夜のコンサート２０２７", "雪の祭典 & ステージ"]
    star = events[0]
    assert star.url == "http://t.pia.jp/pia/event/event.do?eventBundleCd=b0000001"
    lottery = star.sales[0]
    assert lottery.title == "ミュージカル「星の劇場」★2次受付〔東京・大阪〕"
    assert lottery.url == "https://ticket.pia.jp/pia/ticketInformation.do?eventCd=&rlsCd=&lotRlsCd=11111"
    assert (lottery.status, lottery.period) == ("抽選受付中", "～2027/1/12(火) 23:59")
    assert (lottery.start_date, lottery.end_date) == ("2027-02-10", "2027-02-28")
    # Several venues: the visible prefecture summary is dropped.
    assert lottery.venues == ("星の劇場ホール(東京都)", "大阪星の劇場(大阪府)")
    general = star.sales[1]
    assert (general.status, general.period) == ("発売前", "2027/1/23(土) 10:00より発売")
    assert (general.start_date, general.end_date) == ("2027-02-10", "2027-02-10")
    assert general.venues == ("星の劇場ホール(東京都)",)
    assert star.sales[3].status == "抽選受付終了"
    assert star.sales[3].period == ""


def test_pia_sale_rounds_keep_only_dates_still_ahead():
    events = pia.parse_pia_listings(PIA_LISTING)
    rounds = pia.pia_event_rounds(events)

    assert [ticket.name for ticket in rounds] == ["2次受付〔東京・大阪〕", "一般発売", "3次受付"]
    open_lottery, general, upcoming_lottery = rounds
    # An open lottery lists only its close; its opening date is not guessed.
    assert open_lottery.application_start_at is None
    assert open_lottery.application_end_at == "2027-01-12"
    assert open_lottery.round_number == 2
    assert open_lottery.round_type == "platform"
    assert (open_lottery.source, open_lottery.platform, open_lottery.confidence) == ("pia", "pia", 80)
    assert open_lottery.evidence == "抽選受付中 ～2027/1/12(火) 23:59"
    assert open_lottery.url.endswith("lotRlsCd=11111")
    assert general.general_sale_date == "2027-01-23"
    assert general.round_type == "general"
    assert general.membership_required == "no"
    assert (upcoming_lottery.application_start_at, upcoming_lottery.application_end_at) == ("2027-01-20", "2027-01-25")
    assert upcoming_lottery.round_number == 3


def test_pia_round_name_falls_back_to_the_sale_kind():
    sale = pia.PiaSale("星の劇場", "https://ticket.pia.jp/x", "抽選受付中", "～2027/1/12(火) 23:59", None, None, ())
    assert pia.pia_round_name(sale) == "先行抽選"
    assert pia.pia_round_name(dataclasses.replace(sale, status="発売前")) == "一般発売"


def test_pia_rounds_are_saved_with_reminder_alerts():
    today = lm.dt.date(2027, 1, 10)
    open_lottery = pia.pia_event_rounds(pia.parse_pia_listings(PIA_LISTING))[0]
    assert lm.compute_ticket_status(open_lottery, today) == "unknown"
    alerts = lm.lifecycle_alerts_for_round("ミュージカル「星の劇場」", open_lottery, today)
    assert [alert["type"] for alert in alerts] == ["lottery_closing_soon"]


def test_search_pia_sends_pias_own_query(monkeypatch):
    calls = []
    serve_listing(monkeypatch, calls=calls)
    events = pia.search_pia("  星の劇場  ")
    assert len(events) == 3
    assert calls == [(pia.PIA_SEARCH_URL, pia.pia_search_params("星の劇場"))]
    assert list(calls[0][1].items())[0] == ("kw", "星の劇場")


def test_search_pia_is_empty_when_pia_is_unreachable():
    assert pia.search_pia("星の劇場") == []
    assert pia.search_pia("   ") == []


def test_pia_matching_events_drops_unrelated_listings():
    events = pia.parse_pia_listings(PIA_LISTING)
    assert [event.title for event in lm.pia_matching_events("星の劇場", events)] == ["ミュージカル「星の劇場」"]
    assert lm.pia_matching_events("まったく別の公演", events) == []


def test_search_events_adds_pia_after_web_results(monkeypatch):
    serve_listing(monkeypatch)
    web = [lm.SearchResult("星の劇場 公式", "https://star.example/", "公式サイト")]
    monkeypatch.setattr(lm.search, "search_web", lambda keyword, limit=8: web[:limit])
    results = lm.search_events("星の劇場", limit=6)
    assert [result.url for result in results] == [
        "https://star.example/",
        "http://t.pia.jp/pia/event/event.do?eventBundleCd=b0000001",
    ]
    assert results[1].snippet == (
        "チケットぴあ · 抽選受付中 ～2027/1/12(火) 23:59 · 2027-02-10～2027-02-28 · 星の劇場ホール(東京都)、大阪星の劇場(大阪府)"
    )
    assert len(lm.search_events("星の劇場", limit=1)) == 1


def test_search_events_still_answers_from_pia_when_web_search_fails(monkeypatch):
    serve_listing(monkeypatch)

    def blocked(keyword, limit=8):
        raise OSError("search engine refused")

    monkeypatch.setattr(lm.search, "search_web", blocked)
    assert [result.title for result in lm.search_events("星の劇場")] == ["ミュージカル「星の劇場」"]


def test_search_events_reports_web_failure_without_pia_results(monkeypatch):
    def blocked(keyword, limit=8):
        raise OSError("search engine refused")

    monkeypatch.setattr(lm.search, "search_web", blocked)
    with pytest.raises(OSError):
        lm.search_events("星の劇場")


def test_keyword_watch_gets_pia_rounds_and_ticket_links(monkeypatch):
    serve_listing(monkeypatch)
    blocks = lm.build_blocks("星の劇場", search_results=[])

    # Alongside the plain portal search links, the matching Pia event page.
    links = [link.url for link in blocks.general_info.ticket_links]
    assert "http://t.pia.jp/pia/event/event.do?eventBundleCd=b0000001" in links
    assert "http://t.pia.jp/pia/event/event.do?eventCd=3000001" not in links
    assert sorted(ticket.name for ticket in blocks.ticket_info) == ["2次受付〔東京・大阪〕", "3次受付", "一般発売"]


def test_watching_a_pia_event_page_uses_its_listing(monkeypatch):
    serve_listing(monkeypatch)
    url = "https://t.pia.jp/pia/event/event.do?eventBundleCd=b0000001"
    page_html = (
        "<html><head><title>ミュージカル「星の劇場」 | チケットぴあ</title></head><body>"
        "<h1>ミュージカル「星の劇場」</h1><p>一般発売 2027/2/10(水) 星の劇場ホール</p></body></html>"
    )
    monkeypatch.setattr(lm.pipeline, "fetch_page", lambda page_url: lm.parse_page(page_url, page_html))
    monkeypatch.setattr(lm.pipeline, "fetch_site_discovery_pages", lambda page, keyword, limit=4: [])
    blocks = lm.build_exact_event_blocks("ミュージカル「星の劇場」", "", url)

    names = sorted(ticket.name for ticket in blocks.ticket_info)
    assert names == ["2次受付〔東京・大阪〕", "3次受付", "一般発売"]
    general = next(ticket for ticket in blocks.ticket_info if ticket.name == "一般発売")
    # The listing's sale date, not the show date read off the page.
    assert general.general_sale_date == "2027-01-23"


def test_pia_event_key_ignores_host_and_scheme():
    assert lm.pia_event_key("http://t.pia.jp/pia/event/event.do?eventBundleCd=b1") == ("eventBundleCd", "b1")
    assert lm.pia_event_key("https://ticket.pia.jp/pia/event.do?eventCd=9") == ("eventCd", "9")
    assert lm.pia_event_key("https://ticket.pia.jp/pia/ticketInformation.do?eventCd=9") is None
    assert lm.pia_event_key("https://example.com/event.do?eventCd=9") is None


def test_keyword_watch_uses_pia_when_web_search_is_refused(monkeypatch):
    serve_listing(monkeypatch)

    def refused(keyword, limit=8):
        raise OSError("search engine refused")

    monkeypatch.setattr(lm.pipeline, "search_web", refused)
    blocks = lm.build_blocks("星の劇場")
    assert "2次受付〔東京・大阪〕" in [ticket.name for ticket in blocks.ticket_info]


def test_keyword_watch_still_fails_when_neither_web_nor_pia_answers(monkeypatch):
    def refused(keyword, limit=8):
        raise OSError("search engine refused")

    monkeypatch.setattr(lm.pipeline, "search_web", refused)
    with pytest.raises(OSError, match="refused"):
        lm.build_blocks("星の劇場")


def test_search_pia_is_empty_when_pias_charset_is_unknown(monkeypatch):
    def unreadable(url, params=None):
        raise LookupError("unknown encoding: Windows-31J")

    monkeypatch.setattr(pia, "request_html", unreadable)
    assert pia.search_pia("星の劇場") == []


def test_search_pia_is_empty_on_a_cut_off_answer(monkeypatch):
    import http.client

    def cut_off(url, params=None):
        raise http.client.IncompleteRead(b"<section")

    monkeypatch.setattr(pia, "request_html", cut_off)
    assert pia.search_pia("星の劇場") == []


def test_strict_matching_needs_every_word_of_the_keyword():
    events = pia.parse_pia_listings(PIA_LISTING)
    # Loose matching (search results) accepts one shared word...
    assert [event.title for event in lm.pia_matching_events("月夜のコンサート 星の劇場", events)] == [
        "ミュージカル「星の劇場」",
        "月夜のコンサート２０２７",
    ]
    # ...but a watch only takes events that carry the whole keyword.
    assert lm.pia_matching_events("月夜のコンサート 星の劇場", events, strict=True) == []
    assert [event.title for event in lm.pia_matching_events("月夜 2027", events, strict=True)] == [
        "月夜のコンサート２０２７"
    ]
    assert lm.pia_keyword_matches("雪の祭典", "雪の祭典 & ステージ")
    assert not lm.pia_keyword_matches("ABC ツアー 2026", "XYZ ツアー２０２６")
    assert not lm.pia_keyword_matches("  ", "anything")


def test_keyword_watch_skips_unrelated_pia_events_that_share_a_word(monkeypatch):
    serve_listing(monkeypatch)
    blocks = lm.build_blocks("月夜のコンサート 星の劇場", search_results=[])
    assert [ticket for ticket in blocks.ticket_info if ticket.source == "pia"] == []
    assert not [link for link in blocks.general_info.ticket_links if "event.do" in link.url]


def test_keyword_watch_does_not_read_pages_of_a_listed_pia_event(monkeypatch):
    serve_listing(monkeypatch)
    official_url = "https://star.example/"
    pia_page_url = "https://t.pia.jp/pia/event/event.do?eventBundleCd=b0000001"
    official_html = (
        "<html><head><title>ミュージカル「星の劇場」 公式</title></head><body><h1>ミュージカル「星の劇場」</h1>"
        f'<p>公演日 2027/2/10</p><a href="{pia_page_url}">チケットぴあ</a></body></html>'
    )
    fetched = []

    def fake_fetch_page(url):
        fetched.append(url)
        if url == official_url:
            return lm.parse_page(url, official_html)
        raise OSError(f"unexpected fetch {url}")

    monkeypatch.setattr(lm.pipeline, "fetch_page", fake_fetch_page)
    monkeypatch.setattr(lm.pipeline, "fetch_site_discovery_pages", lambda page, keyword, limit=4: [])
    results = [lm.SearchResult("ミュージカル「星の劇場」 公式", official_url, "公式サイト")]
    blocks = lm.build_blocks("星の劇場", search_results=results)

    assert pia_page_url not in fetched
    pia_links = [link.url for link in blocks.general_info.ticket_links if lm.pia_event_codes(link.url)]
    # The official page's https link stands; the listing's http copy is not added.
    assert pia_links == [pia_page_url]
    assert sorted(ticket.name for ticket in blocks.ticket_info if ticket.source == "pia") == [
        "2次受付〔東京・大阪〕",
        "3次受付",
        "一般発売",
    ]


def test_pia_event_codes_and_listed_codes():
    assert lm.pia_event_codes("https://ticket.pia.jp/pia/ticketInformation.do?eventCd=2000001&rlsCd=001") == {
        ("eventCd", "2000001")
    }
    assert lm.pia_event_codes("https://ticket.pia.jp/pia/ticketInformation.do?eventCd=&lotRlsCd=1") == set()
    assert lm.pia_event_codes("https://example.com/event.do?eventCd=9") == set()
    star = pia.parse_pia_listings(PIA_LISTING)[0]
    assert lm.pia_listed_codes(star) == {("eventBundleCd", "b0000001"), ("eventCd", "2000001")}


def test_watching_a_pia_page_by_its_other_code_still_uses_the_listing(monkeypatch):
    serve_listing(monkeypatch)
    # The listing heads this event by eventBundleCd; its sale rows carry eventCd.
    url = "https://t.pia.jp/pia/event/event.do?eventCd=2000001"
    page_html = "<html><head><title>ミュージカル「星の劇場」</title></head><body><p>一般発売 2027/2/10(水)</p></body></html>"
    monkeypatch.setattr(lm.pipeline, "fetch_page", lambda page_url: lm.parse_page(page_url, page_html))
    monkeypatch.setattr(lm.pipeline, "fetch_site_discovery_pages", lambda page, keyword, limit=4: [])
    blocks = lm.build_exact_event_blocks("ミュージカル「星の劇場」", "", url)
    general = next(ticket for ticket in blocks.ticket_info if ticket.name == "一般発売")
    assert general.general_sale_date == "2027-01-23"
