"""Browser and HTTP journey for a disposable Prism installation, with independent MySQL checks."""
from datetime import datetime, timezone
import json
import re
import runpy
from threading import Thread
import shutil
import time
from uuid import uuid4

from playwright.sync_api import sync_playwright


def verify_frontend_brief(page):
    page.locator("summary").filter(has_text="서비스 적용").click()
    page.get_by_role("link", name="프론트엔드 AI 요청서", exact=True).click()
    page.wait_for_url("**/integration#frontend-brief")
    page.locator("#brief-target").wait_for()
    assert page.locator("#brief-copy").is_disabled()
    page.locator("#brief-next").click()
    assert page.evaluate("document.activeElement.id") == "brief-target"
    page.fill("#brief-target", "주문 요약")
    assert not page.locator("#brief-suggest").count()
    assert not page.locator("#brief-ai-review").count()
    assert "구매가 증가" not in page.locator("#brief-preview").input_value()
    page.select_option("#brief-framework", label="Next.js")
    page.locator("#brief-hypothesis").click()
    assert page.locator("#brief-hypothesis").is_disabled()
    assert page.locator("#brief-diff tr").count() == 1
    assert "layout" in page.locator("#brief-diff").inner_text()
    page.locator("#brief-only-diff").uncheck()
    assert "트래픽 비중" in page.locator("#brief-diff").inner_text()
    page.select_option("#brief-base", label="B")
    assert page.locator("#brief-against-name").inner_text() == "A"
    page.fill("#brief-change-1", "적당히 예쁘게")
    page.locator("#brief-findings button").first.click()
    assert page.evaluate("document.activeElement.id") == "brief-change-1"
    assert page.locator("#brief-copy").is_enabled()
    page.fill("#brief-change-1", "총액만 먼저 표시")
    assert page.locator("#brief-quality-count").inner_text() == "기본 검사 통과"
    preview = page.locator("#brief-preview").input_value()
    assert "user-123" not in preview and "userId" not in preview
    spec = json.loads(preview.split("```json\n", 1)[1].split("\n```", 1)[0])
    assert spec["framework"] == "Next.js" and "hydration" in preview and "구매가 증가" in spec["intent"]
    assert spec["experimentKey"] == "journey-first" and spec["goalEvent"] == "purchase"
    assert spec["featureKey"] == "checkout.summary" and spec["defaults"] == {"layout": "standard"}
    assert {v["name"]: v["values"]["layout"] for v in spec["variants"]} == {"A": "standard", "B": "compact"}
    assert spec["variants"][1]["display"] == "총액만 먼저 표시"
    page.reload()
    assert page.locator("#brief-preview").input_value() == preview
    page.fill("#guideEvent", "refund")
    page.locator("form:has(#guideEvent) button").click()
    page.wait_for_url("**/integration?eventName=refund")
    assert page.locator("#brief-target").is_visible()
    assert page.locator("#brief-preview").input_value() == preview
    with page.expect_request("**/brief-version") as check, page.expect_download() as download:
        page.locator("#brief-save").click()
    assert re.fullmatch(r"editVersion=\d+", check.value.post_data)
    assert download.value.path().read_text(encoding="utf-8") == preview
    page.locator(".prism-check-link").click()
    assert page.locator("#implementation-progress").inner_text() == "4/6개 확인"
    assert "목표 전환 5명" in page.locator('[data-implementation-live="A"]').inner_text()
    assert "목표 전환 15명" in page.locator('[data-implementation-live="B"]').inner_text()
    page.check('input[name="implemented"]')
    page.check('input[name="fallbackVerified"]')
    page.get_by_role("button", name="확인 내용 저장").click()
    page.wait_for_selector("#implementation-checklist .alert-success")
    assert page.locator("#implementation-progress").inner_text() == "6/6개 확인"
    assert page.locator("#brief-preview").input_value() == preview
    page.once("dialog", lambda dialog: dialog.accept())
    page.locator("#brief-clear").click()
    page.reload()
    assert not page.locator("#brief-target").input_value()
    assert page.locator("#brief-copy").is_disabled()


def verify_checkout(browser, example, api, key, sql):
    # Start the same loopback-only backend shipped to teams in the release archive.
    server, url = runpy.run_path(str(example))["checkout_server"](api, key)
    with server:
        worker = Thread(target=server.serve_forever, daemon=True)
        worker.start()
        page = browser.new_page()
        page.set_default_timeout(8000)
        try:
            for status in ("ACCEPTED", "DUPLICATE"):
                page.goto(url)
                page.get_by_text("노출 · " + status, exact=True).wait_for()
                html = page.content()
                assert key not in html and "exposureEventId" not in html and "decision" not in html
                layout = page.locator("main").get_attribute("class")
                assert page.get_by_text("배송비").is_visible() == (layout != "compact")
                page.locator("summary").click()
                assert page.get_by_text("배송비").is_visible() == (layout == "compact")
                page.get_by_role("button", name="USD 32.50 모의 결제").click()
                page.get_by_text("구매 · " + status, exact=True).wait_for()
            result = sql("""SELECT i.experiment_key,i.variant,c.amount_minor,c.currency
                FROM log_impression i LEFT JOIN log_conversion c ON c.impression_id=i.id AND c.user_id=i.user_id
                AND c.variant=i.variant AND c.experiment_key=i.experiment_key AND c.event_name='purchase'
                WHERE i.user_id LIKE 'demo-%'""").splitlines()
            variant = {"standard": "A", "wide": "B"}[layout]
            assert result == [f"journey-second\t{variant}\t3250\tUSD"], result
        finally:
            page.close()
            server.shutdown()
            worker.join()


def verify_guardrail_automation(page, admin, click, start_experiment, call, sql):
    from quickstart import wait_for
    page.goto(admin + "/admin/features")
    click("주문 요약 예시 채우기")
    page.fill("#feature-key", "checkout.safety")
    click("기능 등록")
    page.locator("#start-feature-experiment").click()
    page.fill("#experiment-key", "guarded")
    page.fill("#goalEventName", "purchase")
    page.fill("#experiment-description", "결제 화면의 실패율을 감시합니다.")
    page.locator("#variantsContainer [data-settings-fields] select").nth(1).select_option("compact")
    page.fill("#experiment-traffic", "50")
    if not page.locator("#guardrailEvents").is_visible():
        page.get_by_text("일정·배정·가드레일 설정", exact=True).click()
    page.fill("#guardrailEvents", "payment_failed")
    detail = start_experiment()
    page.goto(detail + "/guardrails")
    page.select_option("#control", "A")
    page.fill("#recipient", "oncall")
    page.fill("#sample", "1")
    page.fill("#threshold", "50")
    click("감시 기준 저장")
    page.fill("#auto-minutes", "5")
    page.fill("#auto-steps", "100")
    page.locator("#automation [name=confirmed]").check()
    click("자동화 시작")
    page.get_by_role("button", name="자동화 해제").wait_for()
    assert "다음 참여 100%" in page.locator("#automation").inner_text()
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")

    def evaluate(user):
        return call("evaluate", dict(featureKey="checkout.safety", defaults=dict(layout="standard"), userId=user))

    def send(path, decision, **fields):
        now = datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")
        assert call(path, dict(decision=decision, timestamp=now, **fields))["status"] == "ACCEPTED"

    def samples():
        by_variant = {}
        excluded = None
        for index in range(100):
            user = f"guard-{index}"
            result = evaluate(user)
            decision = result.get("decision")
            if decision:
                by_variant[decision["variant"]] = decision
            elif result["reason"] == "NOT_ELIGIBLE":
                excluded = user
            if len(by_variant) == 2 and excluded:
                return by_variant, excluded
        raise AssertionError("Missing variant or excluded user before expansion")

    # Only the clock boundaries are moved in this disposable DB. Both actions must come from the scheduler.
    where = "WHERE experiment_key='guarded'"
    state = "SELECT status,traffic_allocation FROM experiments " + where
    wait_for(lambda: evaluate("guard-0")["reason"] != "NO_ACTIVE_EXPERIMENT", "guarded experiment", 20)
    arms, excluded = samples()
    assert set(arms) == {"A", "B"}
    for decision in arms.values():
        send("exposures", decision)
    assert sql(state).strip() == "ACTIVE\t50"
    age = "UPDATE experiments SET guardrail_stage_at=UTC_TIMESTAMP(6) - INTERVAL 6 MINUTE " + where
    sql(age)
    wait_for(lambda: sql(state).strip() == "ACTIVE\t100", "automatic traffic increase", 25)
    wait_for(lambda: evaluate(excluded)["source"] == "EXPERIMENT", "newly eligible user", 20)
    assert all(evaluate(d["userId"])["decision"]["variant"] == v for v, d in arms.items())
    send("conversions", arms["B"], eventId=str(uuid4()), eventName="payment_failed")
    wait_for(lambda: sql("SELECT COUNT(*) FROM guardrail_alerts WHERE closed_at IS NULL").strip() == "1",
             "guardrail alert", 25)
    assert sql(state).strip() == "ACTIVE\t100"
    sql(age + "; UPDATE guardrail_alerts SET opened_at=UTC_TIMESTAMP(6) - INTERVAL 6 MINUTE WHERE closed_at IS NULL")
    wait_for(lambda: sql(state).strip() == "PAUSED\t100", "automatic pause", 25)
    wait_for(lambda: evaluate(arms["B"]["userId"])["reason"] == "NO_ACTIVE_EXPERIMENT", "assignment stop", 20)
    actions = sql("SELECT action FROM experiment_changes " + where + " ORDER BY id").splitlines()
    assert actions[-3:] == ["AUTOMATION_ON", "AUTO_INCREASE", "AUTO_PAUSE"], actions
    page.goto(detail)
    assert "실험을 자동으로 일시중지했습니다" in page.locator("#experiment-overview").inner_text()


def verify_journey(admin, api, key, http, sql, started, example):
    def call(path, body):
        status, response = http(api + "/v1/features/" + path, json.dumps(body).encode(),
                                {"Content-Type": "application/json", "X-Prism-Api-Key": key})
        assert status == 200, (path, status, response[:300])
        return json.loads(response)

    def evaluate(user):
        return call("evaluate", {"featureKey": "checkout.summary", "defaults": {"layout": "standard"}, "userId": user})

    def wait_for_value(user, source, experiment=None):
        deadline = time.monotonic() + 20
        while True:
            response = evaluate(user)
            decision = response.get("decision") or {}
            if response["source"] == source and decision.get("experimentKey") == experiment:
                return response
            if time.monotonic() >= deadline:
                raise AssertionError((source, experiment, response))
            time.sleep(.25)

    expected = {}
    conversions = replays = 0
    query = """SELECT i.event_id, i.experiment_key, i.user_id, i.variant, c.event_id, c.experiment_key,
               c.user_id, c.variant, c.event_name FROM log_impression i
               LEFT JOIN log_conversion c ON c.impression_id=i.id WHERE i.user_id LIKE 'journey-%'"""

    def check_db():
        actual = sql(query).splitlines()
        assert sorted(actual) == sorted(expected.values()), "Exposure or conversion attribution differs from the service"

    def send(decision, purchase=False, replay=False):
        nonlocal conversions, replays
        payload = dict(decision=decision, timestamp=datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"))
        path = "conversions" if purchase else "exposures"
        if purchase:
            payload.update(eventId=str(uuid4()), eventName="purchase")
            if replay:
                payload["revenue"] = {"amountMinor": 3250, "currency": "USD"}
        assert call(path, payload)["status"] == "ACCEPTED"
        if replay:
            assert call(path, payload)["status"] == "DUPLICATE"
            if purchase:
                refund = dict(payload, eventId=str(uuid4()), revenue=dict(amountMinor=500, currency="USD",
                                                                          purchaseEventId=payload["eventId"]))
                assert call(path, refund)["status"] == "ACCEPTED"
                assert call(path, refund)["status"] == "DUPLICATE"
                replays += 1
            replays += 1
        if purchase:
            conversions += 1
        exposure = decision["exposureEventId"]
        identity = [decision[k] for k in ("experimentKey", "userId", "variant")]
        conversion = [payload["eventId"], *identity, "purchase"] if purchase else ["NULL"] * 5
        expected[exposure] = "\t".join([exposure, *identity, *conversion])

    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(executable_path=shutil.which("chromium"))
        page = browser.new_page(locale="ko-KR")
        page.set_default_timeout(8000)
        errors = []
        page.on("pageerror", lambda error: errors.append(str(error)))

        def click(text):
            page.get_by_role("button", name=text, exact=True).click()

        def start_experiment(plan_revenue=False):
            page.locator("#submitBtn").click()
            page.wait_for_url(re.compile(r"/experiments/\d+/preflight"))
            detail = page.url.removesuffix("/preflight")
            if plan_revenue:
                page.get_by_role("link", name="표본과 관측 기간", exact=True).click()
                metric = page.locator("#primaryMetric")
                hours = page.locator("#outcomeHours")
                currency = page.locator("#revenueCurrency")
                hours.fill("72")
                for day in (1, 7, 30):
                    metric.select_option(f"RETENTION_D{day}")
                    assert hours.input_value() == str((day + 1) * 24) and not hours.is_editable()
                    assert currency.is_disabled()
                metric.select_option("EVENTS_PER_USER")
                assert hours.input_value() == "72" and hours.is_editable()
                metric.select_option("NET_REVENUE_PER_USER")
                assert hours.input_value() == "168" and not hours.is_editable()
                assert currency.is_visible() and currency.evaluate("(input) => input.validity.valueMissing")
                currency.fill("USD")
                click("분석 계획과 실험 정의 고정")
                summary = page.locator("#metric-results").inner_text()
                assert "USD/명" in summary and "168시간" in summary and "순매출" in summary, summary
                page.get_by_role("link", name="연동과 QA 점검", exact=True).click()
                page.wait_for_url(detail + "/preflight")
            page.locator("input[name=reviewed]").check()
            click("실험 시작")
            page.wait_for_url(detail)
            return detail

        page.goto(admin + "/login")
        page.fill("#username", "admin")
        page.fill("#password", "prism-test-password")
        click("로그인")
        page.locator(".prism-empty").get_by_role("link", name="기능 키 등록").click()
        click("주문 요약 예시 채우기")
        assert page.input_value("#feature-key") == "checkout.summary"
        assert page.input_value("[data-field-key]") == "layout"
        assert page.input_value("[data-field-value]") == "standard"
        click("기능 등록")
        page.locator("#start-feature-experiment").click()
        assert page.input_value("#experiment-feature") == "checkout.summary"
        assert page.locator('#variantsContainer input[name$=".name"]').evaluate_all(
            "(items) => items.map(item => item.value)") == ["A", "B"]
        page.fill("#experiment-key", "journey-first")
        page.fill("#goalEventName", "purchase")
        page.fill("#experiment-description", "결제 요약을 간결하게 만들면 구매가 증가할 것이다.")
        settings = page.locator("#variantsContainer [data-settings-fields] select")
        settings.nth(1).select_option("compact")
        first = start_experiment()
        counts = {"A": 0, "B": 0}
        assert wait_for_value("journey-0", "EXPERIMENT", "journey-first")["reason"] == "ASSIGNED"
        mismatch = call("evaluate", {"featureKey": "checkout.summary", "defaults": {"layout": 0}, "userId": "journey-0"})
        assert mismatch["reason"] == "SETTINGS_MISMATCH" and mismatch.get("decision") is None
        for i in range(300):
            result = evaluate(f"journey-{i}")
            decision = result["decision"]
            variant = decision["variant"]
            assert result["values"]["layout"] == {"A": "standard", "B": "compact"}[variant]
            if counts[variant] >= 20:
                continue
            send(decision, replay=i == 0)
            counts[variant] += 1
            if counts[variant] <= (5 if variant == "A" else 15):
                send(decision, purchase=True, replay=i == 0)
            else:
                delayed = decision
            if i == 0:
                check_db()
                first_seconds = round(time.monotonic() - started, 2)
            if min(counts.values()) == 20:
                break
        assert counts == {"A": 20, "B": 20}
        page.reload()
        assert "목표 전환 확인" in page.locator("#experiment-overview").inner_text()
        verify_frontend_brief(page)
        page.locator("#sdk-node summary").click()
        node = page.locator("#nodeCode").inner_text()
        assert '"featureKey":"checkout.summary"' in node and '"defaults":{"layout":"standard"}' in node
        assert '"eventName":"purchase"' in node and key not in node
        assert "usePrismExposure" in page.locator("#reactCode").inner_text()
        page.goto(admin + "/admin/experiments")
        row = page.locator(".prism-list-table tr").filter(has_text="journey-first")
        assert "40명" in row.inner_text() and row.locator(".prism-list-status a").is_visible()
        page.goto(first + "/business")
        figures = page.locator("#business").inner_text()
        assert "USD" in figures and "27.50" in figures and "D30" in figures, figures
        page.goto(first + "/end")
        click("실험 종료 및 결정 저장")
        panel = page.locator("#feature-release")
        assert "채택 검토 가능" in panel.inner_text() and "50.00%p" in panel.inner_text(), panel.inner_text()
        panel.locator("label").filter(has_text="B 채택").locator("input").check()
        click("운영 결정 저장")
        user = delayed["userId"]
        assert wait_for_value(user, "LIVE")["values"]["layout"] == "compact"
        # A fresh control follows LIVE. Copies preserve their settings until the operator opts in.
        page.goto(admin + "/admin/features")
        page.get_by_role("link", name="checkout.summary 실험 만들기").click()
        assert settings.nth(0).input_value() == "compact"
        assert settings.nth(1).input_value() == "standard"
        page.goto(first)
        page.get_by_role("link", name="복제하여 새 실험").click()
        assert settings.nth(0).input_value() == "standard"
        assert "다릅니다" in page.locator("#feature-baseline").inner_text()
        page.locator("[data-use-live]").click()
        assert settings.nth(0).input_value() == "compact"
        settings.nth(1).select_option("wide")
        page.fill("#experiment-key", "journey-baseline")
        if not page.locator("#guardrailEvents").is_visible():
            page.get_by_text("일정·배정·가드레일 설정", exact=True).click()
        page.fill("#guardrailEvents", "payment_failed")
        page.locator("#submitBtn").click()
        page.wait_for_url(re.compile(r"/experiments/\d+/preflight"))
        assert "현재 운영값 일치" in page.locator("#experiment-preflight").inner_text()
        assert "감시 규칙 0/1" in page.locator("#preflight-GUARDRAILS").inner_text()
        page.goto(page.url.removesuffix("/preflight"))
        assert page.locator("#launch-summary").is_visible() and not page.locator("#experiment-test").count()
        assert page.locator(".prism-launch-variants dd").all_inner_texts() == ["compact", "wide"]
        for width in (390, 1280):
            page.set_viewport_size({"width": width, "height": 900})
            assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        page.goto(first)
        click("이전 운영값으로 복구")
        restored = wait_for_value(user, "DEFAULT")
        assert restored["values"]["layout"] == "standard" and restored["reason"] == "NO_ACTIVE_EXPERIMENT"

        click("다음 가설 제안받기")
        hypothesis = page.input_value("#next-hypothesis")
        evidence = page.locator("#next-experiment").inner_text()
        assert hypothesis and "50.00%p" in evidence and "layout" in evidence
        click("가설로 새 초안 작성")
        assert page.input_value("#experiment-description") == hypothesis and not page.input_value("#experiment-key")
        page.goto(admin + "/admin/experiments")
        repeat_start = time.monotonic()
        page.get_by_role("link", name="journey-first 복제하여 새 실험").click()
        assert page.input_value("#experiment-key") == "" and page.input_value("#goalEventName") == "purchase"
        assert page.input_value("#experiment-feature") == "checkout.summary" and settings.nth(1).input_value() == "compact"
        page.fill("#experiment-key", "journey-second")
        settings.nth(1).select_option("wide")
        original = page.locator('[data-copied-feature] small[id$="-original"]:visible')
        assert original.all_inner_texts() == ['복제한 값 · "compact"']
        second_detail = start_experiment(plan_revenue=True)
        assert second_detail != first
        repeat_seconds = round(time.monotonic() - repeat_start, 2)
        second = wait_for_value(user, "EXPERIMENT", "journey-second")
        send(second["decision"])
        send(delayed, purchase=True)
        check_db()
        assert any(evaluate(f"journey-{i}")["values"]["layout"] == "wide" for i in range(100))
        verify_checkout(browser, example, api, key, sql)
        page.goto(second_detail + "/analysis")
        queue = page.locator("#observation-queue")
        for width in (1280, 390):
            page.set_viewport_size({"width": width, "height": 900})
            assert "미확정 2명" in queue.inner_text(), queue.inner_text()
            assert queue.locator("dd").all_inner_texts() == ["2명", "0명", "0명", "0명"]
            assert queue.evaluate("(el) => el.scrollWidth <= el.clientWidth && el.getBoundingClientRect().right <= innerWidth")
        verify_guardrail_automation(page, admin, click, start_experiment, call, sql)
        page.goto(admin + "/admin/features")
        page.fill("#feature-key", "checkout.message")
        page.fill("#feature-description", "결제 화면 안내")
        click("JSON 직접 입력")
        message = "첫 줄\r\n다음 줄"
        page.fill("#feature-parameters", json.dumps(dict(message=dict(default=message), fee=dict(default=1))))
        click("기능 등록")
        page.locator("#start-feature-experiment").click()
        first_row = page.locator("#variantsContainer .variant-item").first
        first_row.locator("[data-settings-fields] input[type=number]").fill("2")
        assert json.loads(first_row.locator("[data-settings-value]").input_value()) == dict(message=message, fee=2)
        first_row.locator("[data-settings-fields] textarea").fill("한 줄\n두 줄")
        assert json.loads(first_row.locator("[data-settings-value]").input_value())["message"] == "한 줄\n두 줄"
        assert not errors, errors
        browser.close()
    assert (len(expected), conversions, replays) == (41, 21, 3)
    return dict(first_seconds=first_seconds, repeat_seconds=repeat_seconds, exposures=len(expected),
                conversions=conversions, replays=replays, rollback=True, follow_up_draft=True,
                live_control_verified=True, guardrail_preflight_verified=True, guardrail_automation_verified=True,
                primary_metric_verified=True, checkout_verified=True, observation_queue_verified=True,
                feature_shortcut=True, node_guide=True, list_copy=True, attribution_verified=True)
