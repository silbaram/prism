"""Operational release drills against the isolated installation created by verify-distribution."""
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import math
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import threading
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
GATUS = "twinproduction/gatus:v5.25.2@sha256:9ff09fe5eb5e96b7f2126dc95b375a87a7bc16380d5cb9d798af4e0ef36f0049"


def mysql_counters(sql):
    # On the exclusive test database, count server work without sampling the request path.
    rows = sql("""SHOW GLOBAL STATUS
                  WHERE VARIABLE_NAME IN ('Com_select','Com_insert','Com_commit','Innodb_log_waits',
                                          'Innodb_row_lock_time','Innodb_buffer_pool_reads')""")
    return {k: int(v) for k, v in (row.split("\t") for row in rows.splitlines())}


def traffic_timers(sql, metric):
    # Hikari timers cover the API process. MySQL timers include Admin's work under the same DB user.
    timers = {}
    for operation in ("acquire", "usage"):
        data = metric("hikaricp.connections." + operation)
        assert data["baseUnit"] == "seconds", data["baseUnit"]
        values = {m["statistic"]: m["value"] for m in data["measurements"]}
        timers["api_connection_" + operation] = (int(values["COUNT"]), values["TOTAL_TIME"] * 1000)
    rows = sql("""SELECT EVENT_NAME, COUNT_STAR, SUM_TIMER_WAIT
                  FROM performance_schema.events_statements_summary_by_user_by_event_name
                  WHERE USER='prism' AND EVENT_NAME IN
                    ('statement/sql/insert', 'statement/sql/commit', 'statement/sql/select')""")
    for row in rows.splitlines():
        name, count, picoseconds = row.split()
        timers["mysql_" + name.rsplit("/", 1)[-1]] = (int(count), int(picoseconds) / 1e9)
    assert len(timers) == 5, "MySQL statement timing requires performance_schema"
    return timers


def timer_deltas(before, after):
    deltas = {}
    for name, (count, total_ms) in after.items():
        samples = count - before[name][0]
        elapsed = total_ms - before[name][1]
        deltas[name] = dict(count=samples, mean_ms=round(elapsed / samples, 4) if samples else None)
    return deltas


def peak_traffic(event, sql, rates, seconds, *, warmup, metric=None):
    results = []
    for i in range(warmup):
        event("/v1/assign", {"experimentKey": "release-check", "userId": f"warmup-{i}"})
    for stage, rate in enumerate(rates, 1):
        prefix = f"peak-{stage}-{rate}-"
        if metric:
            initial_timers = traffic_timers(sql, metric)
        before = mysql_counters(sql)
        slots = threading.BoundedSemaphore(32)
        scheduled = rate * seconds

        def visit(i, due):
            try:
                identity = {"experimentKey": "release-check", "userId": prefix + str(i)}
                sent = time.monotonic()
                assignment = event("/v1/assign", identity)
                variant = assignment["variant"]
                received = time.monotonic()
                assert assignment["userId"] == identity["userId"] and variant in ("A", "B")
                if i % 5 == 0:
                    event("/v1/conversions/exposure", dict(identity, eventName="purchase", variant=variant,
                                                           impressionId=assignment["remoteImpressionId"]))
                return (variant, (received - due) * 1000, i % 5 == 0, identity["userId"],
                        assignment["remoteImpressionId"], (sent - due) * 1000, (received - sent) * 1000,
                        (time.monotonic() - received) * 1000 if i % 5 == 0 else None, i)
            finally:
                slots.release()

        futures = []
        dropped_by_second = Counter()
        start = time.monotonic()
        with ThreadPoolExecutor(max_workers=32) as pool:
            for i in range(scheduled):
                due = start + i / rate
                time.sleep(max(0, due - time.monotonic()))
                if slots.acquire(blocking=False):
                    futures.append(pool.submit(visit, i, due))
                else:
                    dropped_by_second[i // rate] += 1
        elapsed = time.monotonic() - start
        after = mysql_counters(sql)
        if metric:
            final_timers = traffic_timers(sql, metric)
        failures = Counter(type(f.exception()).__name__ for f in futures if f.exception())
        done = [f.result() for f in futures if not f.exception()]
        def percentile(p, column=1, samples=done):
            values = sorted(sample[column] for sample in samples if sample[column] is not None)
            return round(values[math.ceil(p * len(values)) - 1], 2) if values else None
        readback = sql(f"""SELECT i.variant, i.user_id, i.id, c.id IS NOT NULL
            FROM log_impression i LEFT JOIN log_conversion c ON c.impression_id=i.id
            AND c.user_id=i.user_id AND c.variant=i.variant AND c.experiment_key=i.experiment_key AND c.event_name='purchase'
            WHERE i.experiment_key='release-check' AND i.user_id LIKE '{prefix}%'""")
        observed = readback.splitlines()
        expected = [f"{v}\t{user}\t{impression}\t{int(bought)}" for v, _, bought, user, impression, *_ in done]
        saved = [row.split("\t") for row in observed]
        counts = {v: (sum(a == v for a, *_ in saved), len({u for a, u, *_ in saved if a == v}),
                      sum(int(bought) for a, _, _, bought in saved if a == v)) for v in {row[0] for row in saved}}
        errors = scheduled - len(done)
        result = dict(stage=stage, target_rps=rate, seconds=seconds, scheduled=scheduled, completed=len(done),
                      mysql_delta={k: after[k] - v for k, v in before.items()},
                      dispatch_p95_ms=percentile(.95, 5), request_p95_ms=percentile(.95, 6),
                      purchase_p95_ms=percentile(.95, 7), dropped_by_second=dict(dropped_by_second),
                      first_second_p95_ms=percentile(.95, samples=[r for r in done if r[-1] < rate]),
                      successful_rps=round(len(done) / elapsed, 2), dropped=scheduled-len(futures),
                      errors=dict(failures), error_percent=round(100 * errors / scheduled, 4),
                      p50_ms=percentile(.50), p95_ms=percentile(.95), p99_ms=percentile(.99),
                      direct_db_matches=sorted(observed) == sorted(expected), persisted=counts)
        if metric:
            result["timings"] = timer_deltas(initial_timers, final_timers)
        print("Peak", json.dumps(result), flush=True)
        results.append(result)
    return results


def measure_analysis(sql):
    """Publish all matured observations atomically. The real Admin scheduler completes them."""
    sql("""
        SET time_zone='+00:00';
        SET @start=UTC_TIMESTAMP(6) - INTERVAL 10 DAY;
        START TRANSACTION;
        INSERT INTO experiments (experiment_key,description,goal_event_name,status,configuration_locked)
            VALUES ('fixture-count','','purchase','ENDED',1),('fixture-net','','purchase','ENDED',1),
                   ('fixture-retention','','purchase','ENDED',1),('fixture-rate','','purchase','ENDED',1);
        INSERT INTO variants (experiment_id,name,weight)
            SELECT id,v.name,50 FROM experiments CROSS JOIN (SELECT 'A' name UNION ALL SELECT 'B') v;
        INSERT INTO analysis_plans (experiment_id,control_variant,outcome_hours,lateness_hours,segments_json,
                                    cuped_enabled,created_at,primary_metric,revenue_currency)
            SELECT id,'A',IF(experiment_key='fixture-net',168,48),1,'{}',0,@start - INTERVAL 1 DAY,
                   CASE experiment_key WHEN 'fixture-net' THEN 'NET_REVENUE_PER_USER'
                   WHEN 'fixture-retention' THEN 'RETENTION_D1' WHEN 'fixture-count' THEN 'EVENTS_PER_USER'
                   ELSE 'CONVERSION_RATE' END,IF(experiment_key='fixture-net','USD',NULL)
              FROM experiments;
        INSERT INTO log_impression (experiment_key,variant,user_id,timestamp)
            WITH RECURSIVE numbers(n) AS (SELECT 0 UNION ALL SELECT n+1 FROM numbers WHERE n<49)
            SELECT e.experiment_key,IF(b.n%2=0,'A','B'),CONCAT('bench-',a.n*50+b.n),@start
              FROM experiments e CROSS JOIN numbers a CROSS JOIN numbers b;
        INSERT INTO log_conversion (experiment_key,variant,user_id,impression_id,event_name,timestamp,amount_minor,currency)
            SELECT i.experiment_key,i.variant,i.user_id,i.id,'purchase',@start + INTERVAL h.n HOUR,1500,'USD'
              FROM log_impression i CROSS JOIN (SELECT 1 n UNION ALL SELECT 25 UNION ALL SELECT 26) h
             WHERE CAST(SUBSTRING(i.user_id,7) AS UNSIGNED)%5=0;
        INSERT INTO revenue_refund(event_id,purchase_id,amount_minor,occurred_at)
            SELECT UUID(),id,200,@start + INTERVAL 2 HOUR FROM log_conversion WHERE timestamp=@start + INTERVAL 1 HOUR;
        INSERT INTO analysis_observations (id,experiment_id,user_id,variant,exposure_id,exposed_at,outcome_ends_at,
                                           matures_at,segments_json)
            SELECT SHA2(CONCAT(e.id,':',i.user_id),256),e.id,i.user_id,i.variant,i.id,@start,
                   TIMESTAMPADD(HOUR,a.outcome_hours,@start),TIMESTAMPADD(HOUR,a.outcome_hours+1,@start),'{}'
              FROM log_impression i JOIN experiments e ON e.experiment_key=i.experiment_key
              JOIN analysis_plans a ON a.experiment_id=e.id;
        COMMIT;
    """)
    started = time.monotonic()
    remaining = 10000
    while remaining:
        remaining = int(sql("SELECT COUNT(*) FROM analysis_observations WHERE finalized_at IS NULL"))
        if not remaining:
            break
        if time.monotonic() - started > 240:
            raise TimeoutError(f"{remaining} observations still pending")
        time.sleep(.5)
    seconds = time.monotonic() - started
    checks = sql("""SELECT p.primary_metric,COUNT(*),
        SUM(o.invalid_reason IS NOT NULL OR o.outcome_value IS NULL OR o.outcome_value <>
            IF(CAST(SUBSTRING(o.user_id,7) AS UNSIGNED)%5=0,
               CASE p.primary_metric WHEN 'RETENTION_D1' THEN 1 WHEN 'NET_REVENUE_PER_USER' THEN 4300 ELSE 3 END,0))
        FROM analysis_observations o JOIN analysis_plans p ON o.experiment_id=p.experiment_id
        GROUP BY p.primary_metric""").splitlines()
    assert len(checks) == 4 and all(row.endswith("\t2500\t0") for row in checks), checks
    result = dict(observations=10000, seconds=round(seconds, 2), users_per_second=round(10000/seconds, 1),
                  interval_ms=1000, per_metric=2500, mismatches=0)
    print("Analysis", json.dumps(result), flush=True)
    return result


def prepare_sdk(directory):
    # Resolve the actual ZIP publication with the same independent Gradle consumer as the release build.
    consumer = directory / "sdk-consumer"
    shutil.copytree(ROOT / "prism-sdk/src/test/consumer", consumer)
    shutil.copy(ROOT / "scripts/ReleaseSdkProbe.java", consumer / "src/main/java")
    with (consumer / "build.gradle").open("a") as script:
        script.write('\ndependencies { runtimeOnly "com.h2database:h2:2.4.240" }\n')
    maven = directory / "maven"
    [pom] = (maven / "io/github/silbaram/prism/prism-sdk").glob("*/*.pom")
    subprocess.run([str(ROOT / "gradlew"), "-p", str(consumer), "--console=plain", "--max-workers=2",
                    "-PconsumerType=", "-PmetadataFormat=module", f"-PprismVersion={pom.parent.name}",
                    f"-PprismRepository={maven.as_uri()}", "installDist"], check=True, timeout=300)
    [lib] = (consumer / "build/install").glob("*/lib")
    return lib


def sdk_probe(lib, api, key, mode, *parameters):
    child = subprocess.run(["java", "-Xmx512m", "-cp", str(lib / "*"), "ReleaseSdkProbe", mode, api,
                            *map(str, parameters)], env=dict(os.environ, PRISM_DRILL_KEY=key),
                           text=True, stdout=subprocess.PIPE, check=True, timeout=1800)
    return json.loads(child.stdout.strip())


def sdk_db_counts(sql, mode):
    counts = sql(f"""SELECT COUNT(*), COUNT(DISTINCT i.user_id), COUNT(c.id) FROM log_impression i
        LEFT JOIN log_conversion c ON c.impression_id=i.id AND c.user_id=i.user_id AND c.variant=i.variant
        AND c.event_name='purchase' WHERE i.experiment_key='release-check' AND i.user_id LIKE 'sdk-{mode}-%'""")
    return tuple(map(int, counts.split()))


def local_peak(lib, api, key, sql, rate, seconds, persistent=False):
    mode = "durable" if persistent else "peak"
    storage = [lib.parent / "prism-peak-store"] if persistent else []
    before = mysql_counters(sql)
    measured = sdk_probe(lib, api, key, mode, rate, seconds, *storage)
    after = mysql_counters(sql)
    measured["mysql_delta"] = {k: after[k] - v for k, v in before.items()}
    rows = sql(f"""SELECT i.user_id, i.variant, i.event_id, c.id IS NOT NULL
        FROM log_impression i LEFT JOIN log_conversion c ON c.impression_id=i.id AND c.user_id=i.user_id
        AND c.variant=i.variant AND c.experiment_key=i.experiment_key AND c.event_name='purchase'
        WHERE i.experiment_key='release-check' AND i.user_id LIKE 'sdk-{mode}-%'
        ORDER BY CAST(SUBSTRING_INDEX(i.user_id, '-', -1) AS UNSIGNED)""")
    digest = measured.pop("attribution_sha256")
    measured["db_matches_admitted"] = hashlib.sha256(rows.encode()).hexdigest() == digest
    measured["db_exposures"] = len(rows.splitlines())
    measured["db_conversions"] = sum(row.endswith("\t1") for row in rows.splitlines())
    print("LOCAL", mode, json.dumps(measured), flush=True)
    return measured


def sdk_redeploy(lib, api, key, sql, *, include_capacity):
    results = {}
    modes = ["graceful", "crash", "persist", "remote"]
    if include_capacity:
        modes.append("capacity")
    for mode in modes:
        print(f"SDK {mode} started", flush=True)
        started = time.monotonic()
        if mode == "persist":
            directory = lib.parent / "prism-event-store"
            result = sdk_probe(lib, api, key, mode, directory)
            result.update(sdk_probe(lib, api, key, "reopen", directory))
            assert result["restored"] == result["pending_at_exit"], result
        else:
            result = sdk_probe(lib, api, key, mode)
        exposures, unique_users, conversions = sdk_db_counts(sql, mode)
        result.update(seconds=round(time.monotonic() - started, 2), db_exposures=exposures, db_conversions=conversions,
                      missing_events=result["admitted"] * (1 if mode == "capacity" else 2) - exposures - conversions)
        assert unique_users == exposures and conversions <= exposures <= result["admitted"], result
        if mode == "crash":
            assert 0 <= result["missing_events"] <= result["pending_at_exit"], result
        else:
            assert result["missing_events"] == 0, result
        print("SDK", mode, json.dumps(result), flush=True)
        results[mode] = result
    return results


@contextmanager
def readiness_alerts(directory, api, admin, monitor_port, stop):
    """Run the production monitor configuration and capture authenticated delivery on loopback."""
    token = secrets.token_hex(32)
    received = {}
    class Receiver(BaseHTTPRequestHandler):
        def do_POST(self):
            if self.path != "/oncall" or self.headers.get("Authorization") != f"Bearer {token}":
                self.send_error(403)
                return
            payload = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            received.setdefault((payload["service"], payload["state"]), time.monotonic())
            self.send_response(204)
            self.end_headers()
        def log_message(self, *_):
            pass

    binary = directory / "gatus"
    container = subprocess.check_output(["docker", "create", GATUS], text=True).strip()
    try:
        subprocess.run(["docker", "cp", f"{container}:/gatus", str(binary)], check=True)
    finally:
        subprocess.run(["docker", "rm", container], check=True, stdout=subprocess.DEVNULL)
    with ThreadingHTTPServer(("127.0.0.1", 0), Receiver) as receiver, (directory / "gatus.log").open("w") as log:
        thread = threading.Thread(target=receiver.serve_forever, daemon=True)
        thread.start()
        env = dict(os.environ, GATUS_CONFIG_PATH=str(ROOT / "deploy/monitoring/gatus.yaml"),
                   PRISM_MONITOR_PORT=str(monitor_port), PRISM_API_READINESS_URL=api + "/readyz",
                   PRISM_ADMIN_READINESS_URL=admin + "/readyz", PRISM_ONCALL_TOKEN=token,
                   PRISM_ONCALL_WEBHOOK_URL=f"http://127.0.0.1:{receiver.server_port}/oncall")
        process = subprocess.Popen([str(binary)], env=env, cwd=directory, stdout=log, stderr=subprocess.STDOUT)
        try:
            def healthy():
                if process.poll() is not None:
                    raise RuntimeError("Gatus exited before the drill started")
                with urllib.request.urlopen(f"http://127.0.0.1:{monitor_port}/api/v1/endpoints/statuses", timeout=3) as response:
                    statuses = json.load(response)
                return len(statuses) == 2 and all(s.get("results") and s["results"][-1]["success"] for s in statuses)
            yield healthy, received
        finally:
            stop(process)
            receiver.shutdown()
            thread.join()


def attribution_digest(sql):
    rows = sql("""SELECT i.id,i.user_id,i.variant,COALESCE(c.id,0),COALESCE(c.user_id,''),COALESCE(c.variant,''),
                         COALESCE(c.event_name,'') FROM log_impression i LEFT JOIN log_conversion c ON c.impression_id=i.id
                  WHERE i.experiment_key='release-check' ORDER BY i.id,c.id""")
    return {"joined_rows": len(rows.splitlines()), "sha256": hashlib.sha256(rows.encode()).hexdigest()}
