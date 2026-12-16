"""Start an isolated installation from the release ZIP and exercise its public entry points."""
import contextlib
import argparse
import hashlib
from concurrent.futures import ThreadPoolExecutor
from http.cookiejar import CookieJar
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile


from quickstart import ports, stop, wait_for


def verify(directory, stack, options, report, started):
    db_port, api_port, admin_port = ports(3)
    config = directory / "settings"
    subprocess.run([sys.executable, directory / "init-environment.py", "staging", config, "--mysql-port", str(db_port)],
                   check=True)

    def settings(name):
        path = config / name
        assert path.stat().st_mode & 0o077 == 0
        return dict(line.split("=", 1) for line in path.read_text().splitlines())

    db_env = dict(os.environ, **settings("compose.env"))
    project = db_env["COMPOSE_PROJECT_NAME"]

    def compose(*args, instance=project, port=db_port, **streams):
        return subprocess.run(["docker", "compose", "-p", instance, "-f", "compose.yaml", *args],
                              cwd=directory, env=dict(db_env, PRISM_MYSQL_PORT=str(port)), check=True, **streams)

    stack.callback(compose, "down", "--volumes")
    compose("up", "-d", "--wait", "--wait-timeout", "180")
    process_env = {name: os.environ[name] for name in ("PATH", "HOME", "JAVA_HOME", "LANG") if name in os.environ}
    env = dict(process_env, **settings("database.env"), SERVER_ADDRESS="127.0.0.1",
               SPRING_DATASOURCE_HIKARI_CONNECTIONTIMEOUT="2000")
    key = settings("client.env")["PRISM_CLIENT_API_KEY"]
    session = urllib.request.build_opener(urllib.request.ProxyHandler({}),
                                         urllib.request.HTTPCookieProcessor(CookieJar()))
    anonymous = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def http(url, data=None, headers=None, client=anonymous):
        try:
            response = client.open(urllib.request.Request(url, data, headers or {}), timeout=8)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            return response.status, response.read().decode()

    def health(url, expected_code, expected_status):
        code, body = http(url)
        return code == expected_code and json.loads(body) == {"status": expected_status}

    def start(name, port, **settings):
        log_path = directory / f"{name}.log"
        log = stack.enter_context(log_path.open("w"))
        process = subprocess.Popen(["java", "-Xmx384m", "-jar", f"lib/prism-{name}.jar"],
                                   cwd=directory, env=dict(env, SERVER_PORT=str(port), **settings),
                                   stdout=log, stderr=subprocess.STDOUT)
        stack.callback(stop, process)
        base = f"http://127.0.0.1:{port}"

        def ready():
            if process.poll() is not None:
                raise RuntimeError(f"{name} exited during startup:\n{log_path.read_text()[-3000:]}")
            return health(base + "/readyz", 200, "UP")

        wait_for(ready, f"{name} readiness")
        return base, process

    api_settings = settings("api.env")
    if options.timings:
        # Only the disposable loopback installation exposes metrics, with the existing SDK authentication.
        api_settings["MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE"] = "health,metrics"
    api, api_process = start("api", api_port, **api_settings)

    def read_metric(name):
        status, body = http(api + "/actuator/metrics/" + name, headers={"X-Prism-Api-Key": key})
        if status == 404 and name.startswith("http.server.requests?"):
            return None
        assert status == 200, (name, status)
        return json.loads(body)

    metric = read_metric if options.timings else None
    # BCrypt fixture for prism-test-password, used only on this disposable loopback installation.
    admin_settings = dict(PRISM_ADMIN_USERNAME="admin", SERVER_SERVLET_SESSION_COOKIE_SECURE="false",
                          PRISM_ADMIN_PASSWORD_HASH="$2b$04$LRstVyy4zR4QXm44gykK2ONHlIxElNIiv5nBw.kpCCZzshC5cMXHS")
    if options.measure in ("analysis", "mixed"):
        admin_settings["PRISM_ANALYSIS_FINALIZATION_INTERVAL_MS"] = "1000"
    admin, admin_process = start("admin", admin_port, **admin_settings)

    def submit(path, form_path, fields):
        status, html = http(admin + form_path, client=session)
        assert status == 200
        token = re.search(r'name="_csrf"[^>]*value="([^"]+)"', html).group(1)
        return http(admin + path, urllib.parse.urlencode(dict(fields, _csrf=token)).encode(), client=session)

    assert http(api + "/v1/config")[0] == 401
    login = http(admin + "/login")[1]
    css = re.search(r'href="([^"]+/bootstrap\.min\.css)"', login).group(1)
    assert css.startswith("/")
    status, stylesheet = http(admin + css)
    assert status == 200 and ".form-control{" in stylesheet
    _, home = submit("/login", "/login", {"username": "admin", "password": "prism-test-password"})
    assert "prism-sidebar" in home and "스테이징" in home
    report["installation_seconds"] = round(time.monotonic() - started, 2)
    root_mysql = 'export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"; exec mysql -u root "$@"'

    def sql(query, *, column_names=False, **target):
        return compose("exec", "-T", "mysql", "sh", "-ec", root_mysql, "mysql", "prism", "--batch",
                       "--column-names" if column_names else "--skip-column-names",
                       input=query, capture_output=True, text=True, **target).stdout

    assert sql("SELECT stage,installation_id FROM prism_installation").strip() == "staging\t" + env["PRISM_INSTALLATION_ID"]
    report["environment_verified"] = True
    if options.measure == "analysis":
        from release_measurements import measure_analysis
        report["analysis"] = measure_analysis(sql)
        return
    if options.product:
        integration_started = time.monotonic()
        from product_journey import verify_journey
        report["product"] = verify_journey(admin, api, key, http, sql, integration_started,
                                          directory / "examples" / "checkout.py")
        report["automated_time_targets_met"] = (report["installation_seconds"] <= 900 and
                                                 report["product"]["first_seconds"] <= 600 and
                                                 report["product"]["repeat_seconds"] <= 180)
        print("Product journey", json.dumps(report["product"]), flush=True)

    fields = {"key": "release-check", "description": "checkout", "goalEventName": "purchase",
              "variants[0].name": "A", "variants[0].weight": "50",
              "variants[1].name": "B", "variants[1].weight": "50"}
    status, listing = submit("/admin/experiments", "/admin/experiments/new", fields)
    assert status == 200 and "release-check" in listing
    detail = re.search(r'href="(/admin/experiments/\d+)(?:\?[^"]*)?">release-check</a>', listing).group(1)
    if options.measure == "mixed":
        plan = {"controlVariant": "A"}
        if options.with_segments:
            plan["segments"] = "device=mobile,desktop\nchannel=search,direct"
        assert submit(detail + "/analysis/plan", detail + "/analysis", plan)[0] == 200
        report["mixed_background"] = options.mixed_background
        report["plan_segments"] = options.with_segments
        report["sdk_segments"] = options.with_segments and options.mixed_background in ("both", "sdk")
    preflight = http(admin + detail + "/preflight", client=session)[1]
    version = re.search(r'name="editVersion"[^>]*value="(\d+)"', preflight).group(1)
    launch = re.search(r'name="launchVersion"[^>]*value="([a-f0-9]+)"', preflight).group(1)
    assert submit(detail + "/start", detail + "/preflight", dict(reviewed="true", editVersion=version, launchVersion=launch))[0] == 200
    assert sql("SELECT status FROM experiments WHERE experiment_key='release-check'").strip() == "ACTIVE"

    def event(path, payload):
        status, body = http(api + path, json.dumps(payload).encode(),
                            {"Content-Type": "application/json", "X-Prism-Api-Key": key})
        assert status == 200, (path, status)
        result = json.loads(body)
        assert result["resultCode"] == "0000", (path, result["resultCode"])
        return result

    def measure_http(name, warmup):
        from release_measurements import http_probe, peak_traffic
        report["http_generator"] = "ssh" if options.load_host else "local_process"
        report["http_workers"] = options.http_workers
        report["http_revisit_percent"] = options.revisit_percent
        stages = peak_traffic(event, sql, options.rates, options.seconds, warmup=warmup,
                              probe=http_probe(api_port, key, options.load_host, options.revisit_percent,
                                               options.http_workers), metric=metric)
        report[name] = stages
        report["all_scheduled_verified"] = all(
            stage["direct_db_matches"] and stage["scheduled"] == stage["completed"] for stage in stages)
        if not report["all_scheduled_verified"]:
            scheduled = sum(r["scheduled"] for r in stages)
            completed = sum(r["completed"] for r in stages)
            dropped = sum(r["dropped"] for r in stages)
            refused = sum(r["overload_rejections"] for r in stages)
            other_errors = scheduled - completed - dropped - refused
            print(f"HTTP target not verified: {completed}/{scheduled} completed, {dropped} unsent, "
                  f"{refused} assignment refusals, {other_errors} other errors. Check stage results.",
                  file=sys.stderr, flush=True)
        if options.measure != "mixed":
            check_http(stages)

    def check_http(stages):
        assert all(r["direct_db_matches"] for r in stages), "Database counts differ from client outcomes"
        assert all(not r["errors"] for r in stages), "HTTP request errors recorded"

    if options.measure == "mixed":
        from release_measurements import local_peak, measure_analysis, prepare_sdk, verify_mixed_observations
        # Keep the analysis plan fixed even when removing one or both sources of background work.
        sdk = analysis = None
        with ThreadPoolExecutor(max_workers=2) as pool:
            if options.mixed_background in ("both", "sdk"):
                lib = prepare_sdk(directory)
                seconds = len(options.rates) * options.seconds + 20
                sdk = pool.submit(local_peak, lib, api, key, sql, options.sdk_rate, seconds, True, options.with_segments)
                wait_for(lambda: sdk.done() or sql("SELECT 1 FROM log_impression WHERE user_id LIKE 'sdk-durable-%' LIMIT 1").strip(),
                         "SDK delivery", 30)
                if sdk.done():
                    sdk.result()
                    raise RuntimeError("SDK traffic ended before the HTTP probe")
            if options.mixed_background in ("both", "analysis"):
                ready = threading.Event()
                analysis = pool.submit(measure_analysis, sql, ready=ready)
                wait_for(lambda: ready.is_set() or analysis.done(), "matured observations", 30)
                if analysis.done():
                    analysis.result()
                    raise RuntimeError("No overlapping analysis work")
            measure_http("http", warmup=0)
            if analysis is not None:
                report["analysis"] = analysis.result()
            if sdk is not None:
                report["persistent_peak"] = sdk.result()
        # Keep simultaneous diagnostics even when HTTP requests fail.
        check_http(report["http"])
        sdk_users = 0
        if sdk is not None:
            local = report["persistent_peak"]
            assert local["db_matches_admitted"] and local["assigned"] == local["attempted"]
            assert local["purchases"] == (local["attempted"] + 4) // 5
            assert local["accepted"] + local["duplicate_acks"] == local["assigned"] + local["purchases"]
            assert not any(local[k] for k in ("terminal_rejected", "queue_rejected", "pending_after_drain"))
            sdk_users = local["assigned"]
        report["enrollment"] = verify_mixed_observations(sql, report["http"], sdk_users, report["sdk_segments"])
        return
    if options.measure == "http":
        measure_http("http", warmup=0)
        return

    def visit(customer):
        identity = {"experimentKey": "release-check", "userId": f"customer-{customer:03}"}
        assigned = event("/v1/assign", identity)
        variant = assigned["variant"]
        assert variant in ("A", "B")
        if variant == "A":
            event("/v1/conversions/exposure", dict(identity, eventName="purchase", variant=variant,
                                                   impressionId=assigned["remoteImpressionId"]))
        return identity["userId"], variant

    with ThreadPoolExecutor(max_workers=8) as workers:
        visits = dict(workers.map(visit, range(128)))
    assert set(visits.values()) == {"A", "B"}
    # Recreate only this temporary project's DB container; both JVMs must recover using its volume.
    compose("stop", "mysql")
    for base in (api, admin):
        assert health(base + "/readyz", 503, "DOWN")
        assert health(base + "/livez", 200, "UP")
    compose("up", "-d", "--force-recreate", "--wait", "--wait-timeout", "180", "mysql")
    for base in (api, admin):
        wait_for(lambda: health(base + "/readyz", 200, "UP"), "database reconnection")
    status, html = http(admin + detail + "/events?eventName=purchase", client=session)
    assert status == 200
    for variant in ("A", "B"):
        exposures = list(visits.values()).count(variant)
        metrics = [exposures, exposures, "1.00", "100.00%"] if variant == "A" else [0, 0, "0.00", "0.00%"]
        cells = [variant, exposures, *metrics]
        row = r"\s*".join(rf"<td(?:\s+[^>]*)?>{re.escape(str(cell))}</td>" for cell in cells)
        assert re.search(row, html), f"Restored metrics differ for variant {variant}"

    # Restore the logical backup into a second, empty schema and verify the original attribution.
    with tempfile.TemporaryFile() as backup:
        compose("exec", "-T", "mysql", "sh", "-ec",
                'MYSQL_PWD="$MYSQL_PASSWORD" exec mysqldump -u prism --single-transaction '
                '--no-tablespaces --set-gtid-purged=OFF prism', stdout=backup)
        compose("exec", "-T", "mysql", "sh", "-ec", root_mysql, "mysql", "-e",
                "CREATE DATABASE restored CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin")
        backup.seek(0)
        compose("exec", "-T", "mysql", "sh", "-ec", root_mysql, "mysql", "restored", stdin=backup)
    query = ("SELECT i.user_id, i.variant, c.user_id, c.variant, c.event_name "
             "FROM experiments e JOIN log_impression i ON i.experiment_key=e.experiment_key "
             "LEFT JOIN log_conversion c ON c.impression_id=i.id "
             "WHERE e.experiment_key='release-check' ORDER BY i.user_id")
    restored = compose("exec", "-T", "mysql", "sh", "-ec", root_mysql, "mysql", "restored",
                       "--batch", "--skip-column-names", "-e", query, capture_output=True, text=True)
    expected = []
    for customer, variant in sorted(visits.items()):
        conversion = [customer, variant, "purchase"] if variant == "A" else ["NULL"] * 3
        expected.append("\t".join([customer, variant, *conversion]))
    assert restored.stdout.splitlines() == expected, "Backup lost or misattributed experiment events"
    print(f"Restored {len(visits)} exposures and {list(visits.values()).count('A')} purchases across both variants.")
    if not options.measure:
        return

    from release_measurements import attribution_digest, local_peak, prepare_sdk, readiness_alerts, sdk_redeploy, snapshot_digest

    if options.measure == "endurance":
        # Cross the default 100,000 identity limit with a persistent LOCAL client.
        lib = prepare_sdk(directory)
        result = local_peak(lib, api, key, sql, 120, 834, persistent=True)
        report["endurance"] = result
        assert result["db_matches_admitted"] and result["attempted"] == result["assigned"] == 100080
        assert result["purchases"] == 20016 and result["accepted"] + result["duplicate_acks"] == 120096
        assert not any(result[k] for k in ("terminal_rejected", "queue_rejected", "pending_after_drain"))
        return
    if options.measure in ("all", "peak", "sdk", "restart"):
        lib = prepare_sdk(directory)
        if options.measure in ("all", "peak"):
            measure_http("peak", warmup=40)
            for name in ("local_peak", "persistent_peak"):
                local = local_peak(lib, api, key, sql, max(options.rates), options.seconds, name == "persistent_peak")
                report[name] = local
                assert local["db_matches_admitted"] and local["pending_after_drain"] == 0, "LOCAL delivery differs from DB"
                assert local["accepted"] + local["duplicate_acks"] == local["assigned"] + local["purchases"], "Missing LOCAL ACKs"
        if options.measure in ("all", "sdk", "restart"):
            report["sdk"] = sdk_redeploy(lib, api, key, sql, include_capacity=options.measure != "restart")
    if options.measure not in ("recovery", "all"):
        return

    history = None
    if options.recovery_users:
        from release_measurements import check_history, seed_recovery
        history = seed_recovery(sql, options.recovery_users)
        check_history(sql, history)
        print("Recovery fixture", json.dumps(history), flush=True)

    def dump(output, **target):
        compose("exec", "-T", "mysql", "sh", "-ec",
                'MYSQL_PWD="$MYSQL_PASSWORD" exec mysqldump -u prism --single-transaction '
                '--no-tablespaces --set-gtid-purged=OFF --skip-comments --order-by-primary prism',
                stdout=output, **target)

    monitor_port, replacement_port = ports(2)
    replacement = dict(instance=project + "-recovery", port=replacement_port)
    stack.callback(compose, "down", "--volumes", **replacement)
    relay = None
    if options.point_in_time:
        from recovery_drill import RelayArchive, coordinates
        relay = RelayArchive(stack, compose, sql, replacement)
    with readiness_alerts(directory, api, admin, monitor_port, stop) as (healthy, received), tempfile.TemporaryFile() as backup:
        wait_for(healthy, "independent monitor to observe both healthy services")
        snapshot = attribution_digest(sql)
        before_backup = time.monotonic()
        dump(backup)
        backup_finished = time.monotonic()
        backup_bytes = backup.tell()
        backup.seek(0)
        dump_hash = hashlib.file_digest(backup, "sha256").hexdigest()
        snapshot_hash = snapshot_digest(backup)
        marker = {"experimentKey": "release-check", "userId": "post-backup-marker"}
        if relay:
            relay.receive()
        exposure = event("/v1/assign", marker)
        if relay:
            sql("FLUSH BINARY LOGS")
            event("/v1/conversions/exposure", dict(marker, eventName="purchase", variant=exposure["variant"],
                                                    impressionId=exposure["remoteImpressionId"]))
            cutoff = coordinates(sql)
            snapshot = attribution_digest(sql)
            with tempfile.TemporaryFile() as at_cutoff:
                dump(at_cutoff)
                cutoff_hash = snapshot_digest(at_cutoff)
            assert coordinates(sql) == cutoff, "Source changed during cutoff verification"
            event("/v1/assign", dict(marker, userId="after-cutoff"))
            relay.seal(cutoff)
        outage = time.monotonic()
        compose("stop", "mysql")
        services = ("prism-api", "prism-admin")
        wait_for(lambda: all((s, "TRIGGERED") in received for s in services), "both outage notifications", 90)
        stop(api_process)
        stop(admin_process)
        restore_start = time.monotonic()
        if not relay:
            compose("up", "-d", "--wait", "--wait-timeout", "180", **replacement)
        backup.seek(0)
        compose("exec", "-T", "mysql", "sh", "-ec", root_mysql, "mysql", "prism", stdin=backup, **replacement)
        restore_end = time.monotonic()
        # Check all tables before either service starts writing to the restored instance.
        with tempfile.TemporaryFile() as restored_dump:
            dump(restored_dump, **replacement)
            assert snapshot_digest(restored_dump) == snapshot_hash, "Restored schema or data differs"
        if relay:
            replay = report["point_in_time"] = relay.replay()
            with tempfile.TemporaryFile() as at_cutoff:
                dump(at_cutoff, **replacement)
                assert snapshot_digest(at_cutoff) == cutoff_hash, "Replay differs from the cutoff snapshot"
            assert sql("SELECT COUNT(*) FROM log_impression WHERE user_id='after-cutoff'", **replacement).strip() == "0"
            count = sql("""SELECT COUNT(*) FROM log_impression i JOIN log_conversion c ON c.impression_id=i.id
                           AND c.user_id=i.user_id AND c.variant=i.variant AND c.experiment_key=i.experiment_key
                           WHERE i.user_id='post-backup-marker' AND c.event_name='purchase'""", **replacement)
            assert count.strip() == "1"
            replay.update(verified_cutoff_sha256=cutoff_hash, purchases_restored=1, intentionally_excluded_exposures=1)
        if history:
            check_history(lambda query: sql(query, **replacement), history)
        verified = time.monotonic()
        env["SPRING_DATASOURCE_URL"] = env["SPRING_DATASOURCE_URL"].replace(f":{db_port}/", f":{replacement_port}/")
        start("api", api_port, **api_settings)
        start("admin", admin_port, **admin_settings)
        assert attribution_digest(lambda query: sql(query, **replacement)) == snapshot
        restored = int(sql("SELECT COUNT(*) FROM log_impression WHERE user_id='post-backup-marker'", **replacement))
        assert restored == int(relay is not None)
        assigned = event("/v1/assign", dict(marker, userId="restored-customer"))
        event("/v1/conversions/exposure", dict(marker, userId="restored-customer", eventName="purchase",
                                               variant=assigned["variant"], impressionId=assigned["remoteImpressionId"]))
        _, home = submit("/login", "/login", {"username": "admin", "password": "prism-test-password"})
        assert "release-check" in home
        business_ready = time.monotonic()
        wait_for(lambda: all((s, "RESOLVED") in received for s in services), "both recovery notifications", 90)
        report["recovery"] = dict(backup_bytes=backup_bytes, dump_sha256=dump_hash, history=history,
                                  verified_snapshot_sha256=snapshot_hash,
                                  verification_seconds=round(verified-restore_end, 2),
                                  backup_seconds=round(backup_finished-before_backup, 2),
                                  backup_age_at_outage_seconds=round(outage-before_backup, 2),
                                  preprovisioned_db=bool(relay), db_start_and_import_seconds=round(restore_end-restore_start, 2),
                                  outage_to_business_seconds=round(business_ready-outage, 2),
                                  seconds_from_outage={f"{s}_{state}": round(t-outage, 2) for (s,state),t in received.items()},
                                  snapshot=snapshot, post_backup_exposures_lost=1 - restored)
        if options.max_recovery_seconds is not None:
            assert business_ready - outage <= options.max_recovery_seconds, "Recovery exceeded time budget"
        if options.max_lost_events is not None:
            assert 1 - restored <= options.max_lost_events, "Recovery exceeded loss budget"


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("archive", type=Path)
    parser.add_argument("--product", action="store_true", help="Check the operator journey using Playwright and Chromium")
    parser.add_argument("--measure", nargs="?", const="all", choices=("all", "analysis", "http", "mixed", "peak", "sdk", "restart", "recovery", "endurance"),
                        help="Run all operational drills or repeat one independently")
    parser.add_argument("--timings", action="store_true",
                        help="Collect API connection and MySQL statement timers before and after each HTTP stage")
    parser.add_argument("--require-all-scheduled", action="store_true",
                        help="Fail after saving the report if any scheduled HTTP visits were not sent")
    parser.add_argument("--rates", nargs="+", type=int, default=[25, 75, 150])
    parser.add_argument("--http-workers", type=int, default=32, help="Concurrent HTTP visits per load generator (1–128)")
    parser.add_argument("--load-host", help="Trusted SSH alias for the HTTP generator (requires Python 3.11+)")
    parser.add_argument("--mixed-background", choices=("both", "sdk", "analysis", "none"),
                        help="Concurrent work during mixed HTTP stages, keeping the same plan (default: both)")
    parser.add_argument("--sdk-rate", type=int, default=120, help="Concurrent disk-backed LOCAL users per second in mixed mode")
    parser.add_argument("--revisit-percent", type=int, default=0, help="Fraction of HTTP visits returning within each stage (0–99 percent)")
    parser.add_argument("--with-segments", action="store_true", help="Attach and verify device and channel on mixed SDK traffic")
    parser.add_argument("--seconds", type=int, default=30, help="Duration of each peak stage")
    parser.add_argument("--point-in-time", action="store_true", help="Replay MySQL relay logs up to an exact transaction on a standby")
    parser.add_argument("--max-recovery-seconds", type=int, help="Fail if outage to verified business recovery exceeds this time")
    parser.add_argument("--max-lost-events", type=int, help="Fail if more expected events are lost before the chosen recovery point")
    parser.add_argument("--recovery-users", type=int, default=0,
                        help="Seed up to 1,000,000 historical users before the disaster recovery drill")
    parser.add_argument("--report", type=Path, help="Write measured results to this JSON file")
    options = parser.parse_args()
    if not 0 <= options.recovery_users <= 1_000_000 or (
            options.recovery_users and options.measure not in ("recovery", "all")):
        parser.error("--recovery-users requires --measure recovery or all and 0–1,000,000 users")
    budgets = (options.max_recovery_seconds, options.max_lost_events)
    if (options.point_in_time or any(v is not None for v in budgets)) and options.measure not in ("recovery", "all"):
        parser.error("recovery options require --measure recovery or all")
    if any(v is not None and v < 0 for v in budgets):
        parser.error("recovery budgets must be non-negative")
    if not __debug__:
        parser.error("verification requires Python assertions")
    if options.product and options.measure in ("analysis", "http", "mixed"):
        parser.error("run the cold HTTP and analysis checks on a fresh installation without --product")
    if options.load_host is not None and (not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]*", options.load_host)
                                          or options.measure not in ("http", "mixed", "peak", "all")):
        parser.error("--load-host requires a trusted SSH alias and --measure http, mixed, peak, or all")
    if options.mixed_background and options.measure != "mixed":
        parser.error("--mixed-background requires --measure mixed")
    options.mixed_background = options.mixed_background or "both"
    if options.with_segments and options.measure != "mixed":
        parser.error("--with-segments requires --measure mixed")
    if not 0 <= options.revisit_percent <= 99 or (options.revisit_percent and options.measure not in ("http", "mixed", "peak", "all")):
        parser.error("--revisit-percent requires HTTP traffic and a percentage from 0 through 99")
    if options.require_all_scheduled and options.measure not in ("http", "mixed", "peak", "all"):
        parser.error("--require-all-scheduled requires --measure http, mixed, peak, or all")
    if options.timings and options.measure not in ("http", "mixed", "peak", "all"):
        parser.error("--timings requires --measure http, mixed, peak, or all")
    if not 1 <= options.http_workers <= 128:
        parser.error("--http-workers must be between 1 and 128")
    if min(options.rates) <= 0 or options.seconds <= 0 or options.sdk_rate <= 0:
        parser.error("rates must be positive integers and seconds must be positive")
    archive = options.archive.resolve(strict=True)
    report = {"archive": archive.name, "completed": False}
    if options.measure or options.product:
        with archive.open("rb") as bundle:
            report["archive_sha256"] = hashlib.file_digest(bundle, "sha256").hexdigest()
    started = time.monotonic()
    with tempfile.TemporaryDirectory(prefix="prism-release-", dir=archive.parent) as tmp, contextlib.ExitStack() as stack:
        directory = Path(tmp)
        with zipfile.ZipFile(archive) as bundle:
            bundle.extractall(directory)
        for script in ("schema.sql", "app-grants.sql"):
            (directory / script).chmod(0o644)  # Read-only bind mounts are opened by the mysql container user.
        try:
            verify(directory, stack, options, report, started)
            report["completed"] = True
        finally:
            if options.report:
                options.report.write_text(json.dumps(report, indent=2) + "\n")
    if report.get("all_scheduled_verified") is False:
        if options.require_all_scheduled:
            raise SystemExit("HTTP target failed: not all scheduled requests were sent.")
        print("Measurement completed with unsent HTTP requests.")
    else:
        print("Selected release checks completed")
