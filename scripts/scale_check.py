"""Admin response times at increasing history sizes in the isolated release installation."""
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import json
import re
import runpy
import statistics
import time

from release_measurements import seed_recovery, check_history


def verify_metrics(users, events, business):
    lines = re.findall(r"<tr>(.*?)</tr>", business, re.S)
    for index, arm in enumerate("AB"):
        exposed = len(range(index, users, 2))
        orders = len(range(5 * index, users, 10))
        refunds = len(range(25 * index, users, 50))
        net = Decimal(3250 * orders - 500 * refunds) / 100
        row = r"\s*".join(rf"<td(?:\s+[^>]*)?>{value}</td>" for value in (arm, exposed, orders, orders))
        assert re.search(row, events), f"Exposure or purchase count differs for {arm}"
        revenue = [line for line in lines if f"<strong>{arm}</strong>" in line and "<small>USD</small>" in line]
        assert len(revenue) == 1, f"Missing or duplicate USD row for {arm}"
        for label, tag, value in (("노출", "span", exposed), ("유효 주문", "span", orders),
                                  ("순매출", "strong", f"{net:.2f}")):
            cell = rf'<td data-label="{label}">\s*<{tag}>{re.escape(str(value))}</{tag}>'
            assert re.search(cell, revenue[0]), f"{label} differs for {arm}"

        # The fixture started 30 days ago. Purchases at +1 h are outside every return window.
        retention = [line for line in lines if f'scope="row">{arm}</th>' in line]
        actual = [re.findall(r"<td[^>]*>([^<]*)</td>", line)[:3] for line in retention]
        assert actual == [["D1", str(exposed), "0"], ["D7", str(exposed), "0"], ["D30", "0", "0"]], \
            f"Retention counts differ for {arm}: {actual}"


def measure(sql, get, sizes, report):
    for users in sizes:
        key = f"history-{users}"
        fixture = seed_recovery(sql, users, key)
        check_history(sql, fixture, key)
        experiment = int(sql(f"SELECT id FROM experiments WHERE experiment_key='{key}'"))
        space = sql("""ANALYZE TABLE log_impression,log_conversion,revenue_refund,analysis_observations,event_receipts;
            SET SESSION information_schema_stats_expiry=0;
            SELECT SUM(data_length),SUM(index_length) FROM information_schema.tables WHERE table_schema='prism'""")
        data, indexes = map(int, space.splitlines()[-1].split())
        result = dict(fixture, database_bytes=data + indexes, data_bytes=data, index_bytes=indexes)
        report.append(result)
        responses = {"events": [], "business": []}
        for route, path in (("events", "events?eventName=purchase"), ("business", "business")):
            times = []
            for _ in range(4):
                start = time.monotonic()
                status, body = get(f"/admin/experiments/{experiment}/{path}")
                times.append(round((time.monotonic() - start) * 1000, 2))
                assert status == 200, f"{route} returned {status}"
                responses[route].append(body)
            result[route] = dict(first_ms=times[0], samples_ms=times[1:], median_ms=statistics.median(times[1:]))
        for events, business in zip(responses["events"], responses["business"], strict=True):
            verify_metrics(users, events, business)
        result["verified"] = True
        print("History", json.dumps(result), flush=True)


def check_archive(sql, container, directory, users):
    archive = runpy.run_path(str(directory / "archive_history.py"))
    export = archive["export"]
    key = f"history-{users}"
    experiment = int(sql(f"SELECT id FROM experiments WHERE experiment_key='{key}'"))
    cutoff = datetime.now(timezone.utc) - timedelta(days=5)
    # Keep a late refund exactly on the proposed archive boundary.
    sql(f"""SET time_zone='+00:00';
        UPDATE experiments SET updated_at=UTC_TIMESTAMP() - INTERVAL 10 DAY WHERE id={experiment};
        UPDATE revenue_refund SET occurred_at='{cutoff.replace(tzinfo=None)}'
          WHERE purchase_id=(SELECT MIN(id) FROM log_conversion WHERE experiment_key='{key}' AND refunded_minor>0)""")
    target = directory / "archive.sqlite"
    command = archive["client"](container)
    try:
        export(command, experiment, cutoff, target)
    except ValueError as error:
        if "too recent" not in str(error):
            raise
    else:
        raise AssertionError("Experiment with refund on boundary was archived")
    assert not target.exists()
    result = export(command, experiment, cutoff + timedelta(microseconds=1), target)
    counts = result["counts"]
    assert counts["log_impression"] == counts["analysis_observations"] == users
    assert counts["log_conversion"] == (users + 4) // 5 and counts["revenue_refund"] == (users + 24) // 25
    check_history(sql, dict(users=users, purchases=counts["log_conversion"], refunds=counts["revenue_refund"]), key)
    return dict(result, boundary_verified=True, attribution_verified=True)
