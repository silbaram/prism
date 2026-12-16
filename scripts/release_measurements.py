"""Operational release drills against the isolated installation created by verify-distribution."""
from contextlib import contextmanager
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import math
import os
from pathlib import Path
import re
import secrets
import shlex
import shutil
import subprocess
import sys
import threading
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
GATUS = "twinproduction/gatus:v5.25.2@sha256:9ff09fe5eb5e96b7f2126dc95b375a87a7bc16380d5cb9d798af4e0ef36f0049"


def host_cpu_ticks():
    """Local Linux host counters, including time withheld by the hypervisor. No remote access."""
    try:
        with Path("/proc/stat").open() as source:
            fields = source.readline().split()
        if len(fields) >= 9 and fields[0] == "cpu":
            # nice and user already include guest time.
            ticks = [int(value) for value in fields[1:9]]
            return sum(ticks), ticks[7]
    except (OSError, ValueError):
        pass
    return None


def steal_percent(before, after):
    if before and after and after[0] > before[0]:
        elapsed, stolen = after[0] - before[0], after[1] - before[1]
        if 0 <= stolen <= elapsed:
            return round(100 * stolen / elapsed, 2)
    return None


def mysql_counters(sql):
    # On the exclusive test database, count server work without sampling the request path.
    rows = sql("""SHOW GLOBAL STATUS
                  WHERE VARIABLE_NAME IN ('Com_select','Com_insert','Com_update','Com_commit','Innodb_log_waits',
                                          'Innodb_row_lock_time','Innodb_buffer_pool_reads')""")
    return {k: int(v) for k, v in (row.split("\t") for row in rows.splitlines())}


def traffic_timers(sql, metric):
    # Hikari timers cover the API process. MySQL timers include Admin's work under the same DB user.
    timers = {}
    for label, name in (
        ("api_connection_acquire", "hikaricp.connections.acquire"),
        ("api_connection_usage", "hikaricp.connections.usage"),
        ("api_assignment", "http.server.requests?tag=uri:/v1/assign"),
        ("api_purchase", "http.server.requests?tag=uri:/v1/conversions/exposure"),
    ):
        data = metric(name)
        if data is None and name.startswith("http.server.requests?"):
            # Micrometer creates the tagged timer on the first request to the route.
            timers[label] = (0, 0)
            continue
        assert data["baseUnit"] == "seconds", data["baseUnit"]
        values = {m["statistic"]: m["value"] for m in data["measurements"]}
        timers[label] = (int(values["COUNT"]), values["TOTAL_TIME"] * 1000)
    rows = sql("""SELECT EVENT_NAME, COUNT_STAR, SUM_TIMER_WAIT
                  FROM performance_schema.events_statements_summary_by_user_by_event_name
                  WHERE USER='prism' AND EVENT_NAME IN
                    ('statement/sql/insert', 'statement/sql/update', 'statement/sql/commit', 'statement/sql/select')""")
    for row in rows.splitlines():
        name, count, picoseconds = row.split()
        timers["mysql_" + name.rsplit("/", 1)[-1]] = (int(count), int(picoseconds) / 1e9)
    assert len(timers) == 8, "MySQL statement timing requires performance_schema"
    return timers


def timer_deltas(before, after):
    deltas = {}
    for name, (count, total_ms) in after.items():
        samples = count - before[name][0]
        elapsed = total_ms - before[name][1]
        assert samples >= 0 and elapsed >= -0.0001, f"Timer reset during stage: {name}"
        deltas[name] = dict(count=samples, mean_ms=round(elapsed / samples, 4) if samples else None)
    return deltas


def http_probe(api_port, key, host=None, revisit_percent=0, workers=32):
    script = ROOT / "scripts/http_probe.py"
    command = [sys.executable, "-I", str(script)]
    if host:
        # Forward only the disposable API, never the DB, Admin, or a production URL.
        forward = f"127.0.0.1:{api_port}:127.0.0.1:{api_port}"
        command = ["ssh", "-T", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes",
                   "-o", "ExitOnForwardFailure=yes", "-o", "ForwardAgent=no", "-R", forward,
                   "--", host, "python3 -I -c " + shlex.quote(script.read_text())]

    def run(stage, rate, seconds):
        # The ephemeral test key travels on stdin, outside command lines, logs and reports.
        data = dict(api_port=api_port, key=key, stage=stage, rate=rate, seconds=seconds,
                    revisit_percent=revisit_percent, workers=workers)
        process = subprocess.run(command, input=json.dumps(data), text=True, stdout=subprocess.PIPE,
                                 timeout=seconds + 60, check=True)
        return json.loads(process.stdout)
    return run


def assignment_check(stages, max_p95_ms, max_cold_p95_ms):
    """Require complete, reconciled traffic even if slow or missing visits would lower p95."""
    violations = []
    for index, stage in enumerate(stages):
        if stage["completed"] != stage["scheduled"] or not stage["direct_db_matches"]:
            violations.append(dict(stage=stage["stage"], reason="incomplete_or_unmatched"))
        limits = [("p95_ms", max_p95_ms)]
        if index == 0:
            limits.append(("first_second_p95_ms", max_cold_p95_ms))
        for field, limit in limits:
            actual = stage[field]
            if limit is not None and (actual is None or actual > limit):
                violations.append(dict(stage=stage["stage"], reason=field, actual_ms=actual, limit_ms=limit))
    return dict(max_p95_ms=max_p95_ms, max_cold_p95_ms=max_cold_p95_ms,
                passed=bool(stages) and not violations, violations=violations)


# Join on the exposure ID alone so that an incorrectly attributed conversion cannot
# disappear from the readback and look like a correct visit without a purchase.
PURCHASE_STATE = """CASE WHEN c.id IS NULL THEN 0
    WHEN c.user_id=i.user_id AND c.variant=i.variant AND c.experiment_key=i.experiment_key
         AND c.event_name='purchase' THEN 1 ELSE -1 END"""


def peak_traffic(event, sql, rates, seconds, *, warmup, probe, metric=None):
    results = []
    for i in range(warmup):
        event("/v1/assign", {"experimentKey": "release-check", "userId": f"warmup-{i}"})
    for stage, rate in enumerate(rates, 1):
        prefix = f"peak-{stage}-{rate}-"
        if metric:
            initial_timers = traffic_timers(sql, metric)
        before = mysql_counters(sql)
        scheduled = rate * seconds
        cpu_before = host_cpu_ticks()
        response = probe(stage, rate, seconds)
        cpu_steal = steal_percent(cpu_before, host_cpu_ticks())
        done, failures = response["done"], response["failures"]
        elapsed = response["elapsed"]
        dropped_by_second = response["dropped_by_second"]
        dropped = sum(dropped_by_second.values())
        assert len(done) + sum(failures.values()) + dropped == scheduled
        after = mysql_counters(sql)
        if metric:
            final_timers = traffic_timers(sql, metric)
        def percentile(p, column=1, samples=done):
            values = sorted(sample[column] for sample in samples if sample[column] is not None)
            return round(values[math.ceil(p * len(values)) - 1], 2) if values else None
        def mean(column):
            return round(sum(row[column] for row in done) / len(done), 2) if done else None

        readback = sql(f"""SELECT i.variant, i.user_id, i.id, {PURCHASE_STATE}
            FROM log_impression i LEFT JOIN log_conversion c ON c.impression_id=i.id
            WHERE i.experiment_key='release-check' AND i.user_id LIKE '{prefix}%'""")
        observed = readback.splitlines()
        expected = [f"{v}\t{user}\t{impression}\t{int(bought)}" for v, _, bought, user, impression, *_ in done]
        saved = [row.split("\t") for row in observed]
        counts = {v: (sum(a == v for a, *_ in saved), len({u for a, u, *_ in saved if a == v}),
                      sum(bought == "1" for a, _, _, bought in saved if a == v)) for v in {row[0] for row in saved}}
        visitors = {}
        first, repeat = [], []
        for row in done:  # Futures are collected in dispatch order, regardless of the completion order.
            user = row[3]
            (repeat if user in visitors else first).append(row)
            assert visitors.setdefault(user, row[0]) == row[0], "Variant changed on a return visit"
        first_second = [r for r in done if r[-1] < rate]
        errors = scheduled - len(done)
        result = dict(stage=stage, target_rps=rate, seconds=seconds, scheduled=scheduled, completed=len(done),
                      unique_users=len(first), return_visits=len(repeat),
                      returning_purchases=sum(row[2] for row in repeat),
                      new_p95_ms=percentile(.95, samples=first), returning_p95_ms=percentile(.95, samples=repeat),
                      mysql_delta={k: after[k] - v for k, v in before.items()},
                      host_cpu_steal_percent=cpu_steal,
                      dispatch_mean_ms=mean(5), request_mean_ms=mean(6),
                      dispatch_p95_ms=percentile(.95, 5), request_p95_ms=percentile(.95, 6),
                      purchase_p95_ms=percentile(.95, 7), dropped_by_second=dict(dropped_by_second),
                      first_second_completed=len(first_second),
                      first_second_p95_ms=percentile(.95, samples=first_second),
                      first_second_request_p95_ms=percentile(.95, 6, first_second),
                      first_second_purchases=sum(row[2] for row in first_second),
                      first_second_purchase_p95_ms=percentile(.95, 7, first_second),
                      successful_rps=round(len(done) / elapsed, 2), dropped=dropped,
                      overload_rejections=failures.get("AssignmentBusy", 0),
                      errors=dict(failures), error_percent=round(100 * errors / scheduled, 4),
                      p50_ms=percentile(.50), p95_ms=percentile(.95), p99_ms=percentile(.99),
                      direct_db_matches=sorted(observed) == sorted(expected), persisted=counts)
        if metric:
            timings = result["timings"] = timer_deltas(initial_timers, final_timers)
            for label, expected_count in (("api_assignment", len(done)), ("api_purchase", sum(r[2] for r in done))):
                assert timings[label]["count"] >= expected_count, f"Missing server timings for {label}"
        print("Peak", json.dumps(result), flush=True)
        results.append(result)
    return results


def measure_analysis(sql, *, ready=None):
    """Publish all matured observations atomically. The real Admin scheduler completes them."""
    sql("""
        SET time_zone='+00:00';
        SET @start=UTC_TIMESTAMP(6) - INTERVAL 10 DAY;
        START TRANSACTION;
        INSERT INTO experiments (experiment_key,description,goal_event_name,status,configuration_locked)
            VALUES ('fixture-count','','purchase','ENDED',1),('fixture-net','','purchase','ENDED',1),
                   ('fixture-retention','','purchase','ENDED',1),('fixture-rate','','purchase','ENDED',1);
        INSERT INTO variants (experiment_id,name,weight)
            SELECT id,v.name,50 FROM experiments CROSS JOIN (SELECT 'A' name UNION ALL SELECT 'B') v
             WHERE experiment_key LIKE 'fixture-%';
        INSERT INTO analysis_plans (experiment_id,control_variant,outcome_hours,lateness_hours,segments_json,
                                    cuped_enabled,created_at,primary_metric,revenue_currency)
            SELECT id,'A',IF(experiment_key='fixture-net',168,48),1,'{}',0,@start - INTERVAL 1 DAY,
                   CASE experiment_key WHEN 'fixture-net' THEN 'NET_REVENUE_PER_USER'
                   WHEN 'fixture-retention' THEN 'RETENTION_D1' WHEN 'fixture-count' THEN 'EVENTS_PER_USER'
                   ELSE 'CONVERSION_RATE' END,IF(experiment_key='fixture-net','USD',NULL)
              FROM experiments WHERE experiment_key LIKE 'fixture-%';
        INSERT INTO log_impression (experiment_key,variant,user_id,timestamp)
            WITH RECURSIVE numbers(n) AS (SELECT 0 UNION ALL SELECT n+1 FROM numbers WHERE n<49)
            SELECT e.experiment_key,IF(b.n%2=0,'A','B'),CONCAT('bench-',a.n*50+b.n),@start
              FROM experiments e CROSS JOIN numbers a CROSS JOIN numbers b WHERE e.experiment_key LIKE 'fixture-%';
        INSERT INTO log_conversion (experiment_key,variant,user_id,impression_id,event_name,timestamp,amount_minor,currency)
            SELECT i.experiment_key,i.variant,i.user_id,i.id,'purchase',@start + INTERVAL h.n HOUR,1500,'USD'
              FROM log_impression i CROSS JOIN (SELECT 1 n UNION ALL SELECT 25 UNION ALL SELECT 26) h
             WHERE i.experiment_key LIKE 'fixture-%' AND CAST(SUBSTRING(i.user_id,7) AS UNSIGNED)%5=0;
        INSERT INTO revenue_refund(event_id,purchase_id,amount_minor,occurred_at)
            SELECT UUID(),id,200,@start + INTERVAL 2 HOUR FROM log_conversion
             WHERE experiment_key LIKE 'fixture-%' AND timestamp=@start + INTERVAL 1 HOUR;
        INSERT INTO analysis_observations (id,experiment_id,user_id,variant,exposure_id,exposed_at,outcome_ends_at,
                                           matures_at,segments_json)
            SELECT SHA2(CONCAT(e.id,':',i.user_id),256),e.id,i.user_id,i.variant,i.id,@start,
                   TIMESTAMPADD(HOUR,a.outcome_hours,@start),TIMESTAMPADD(HOUR,a.outcome_hours+1,@start),'{}'
              FROM log_impression i JOIN experiments e ON e.experiment_key=i.experiment_key
              JOIN analysis_plans a ON a.experiment_id=e.id WHERE e.experiment_key LIKE 'fixture-%';
        COMMIT;
    """)
    started = time.monotonic()
    if ready is not None:
        ready.set()
    remaining = 10000
    while remaining:
        remaining = int(sql("SELECT COUNT(*) FROM analysis_observations WHERE finalized_at IS NULL AND user_id LIKE 'bench-%'"))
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
        WHERE o.user_id LIKE 'bench-%' GROUP BY p.primary_metric""").splitlines()
    assert len(checks) == 4 and all(row.endswith("\t2500\t0") for row in checks), checks
    result = dict(observations=10000, seconds=round(seconds, 2), users_per_second=round(10000/seconds, 1),
                  interval_ms=1000, per_metric=2500, mismatches=0)
    print("Analysis", json.dumps(result), flush=True)
    return result


def verify_mixed_observations(sql, stages, sdk_users, with_segments=False):
    enrolled, mismatches, lag_us, segmented, nonempty = sql("""
        WITH visits AS (
            SELECT e.id AS experiment_id, i.user_id, MIN(i.timestamp) AS first_at, MAX(i.timestamp) AS last_at,
                   MIN(i.variant) AS variant, COUNT(DISTINCT i.variant) AS variants
            FROM log_impression i JOIN experiments e ON e.experiment_key=i.experiment_key
            WHERE e.experiment_key='release-check' GROUP BY e.id,i.user_id
        )
        SELECT COUNT(*), SUM(v.variants<>1 OR o.id IS NULL OR i.id IS NULL OR i.user_id<>v.user_id
            OR i.experiment_key<>'release-check' OR i.timestamp<>v.first_at OR o.variant<>v.variant
            OR o.exposed_at<>v.first_at OR o.invalid_reason IS NOT NULL OR o.finalized_at IS NOT NULL),
            TIMESTAMPDIFF(MICROSECOND, MAX(IF(v.user_id LIKE 'peak-%',v.last_at,NULL)),
                MAX(IF(v.user_id LIKE 'sdk-durable-%',v.last_at,NULL))),
            COUNT(IF(v.user_id LIKE 'sdk-durable-%' AND JSON_LENGTH(o.segments_json)=2
                AND JSON_UNQUOTE(JSON_EXTRACT(o.segments_json,'$.device')) =
                    IF(MOD(SUBSTRING_INDEX(v.user_id,'-',-1),2)=0,'mobile','desktop')
                AND JSON_UNQUOTE(JSON_EXTRACT(o.segments_json,'$.channel')) =
                    IF(MOD(SUBSTRING_INDEX(v.user_id,'-',-1),3)=0,'search','direct'),1,NULL)),
            COUNT(IF(JSON_LENGTH(o.segments_json)>0,1,NULL))
        FROM visits v LEFT JOIN analysis_observations o ON o.experiment_id=v.experiment_id AND o.user_id=v.user_id
        LEFT JOIN log_impression i ON i.id=o.exposure_id
    """).split()
    enrolled, mismatches, segmented, nonempty = map(int, (enrolled, mismatches, segmented, nonempty))
    assert enrolled == sdk_users + sum(stage["unique_users"] for stage in stages) and not mismatches
    assert segmented == nonempty == (sdk_users if with_segments else 0), "Unexpected SDK segment attribution"
    if sdk_users:
        assert lag_us != "NULL" and int(lag_us) >= 0, "SDK input ended before HTTP traffic finished"
        lag_ms = int(lag_us) // 1000
    else:
        assert lag_us == "NULL", "Unexpected SDK traffic during isolated run"
        lag_ms = None
    return dict(enrolled=enrolled, mismatches=mismatches, sdk_tail_ms=lag_ms, sdk_segmented=segmented)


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
    counts = sql(f"""SELECT COUNT(*), COUNT(DISTINCT i.user_id), COUNT(c.id), COALESCE(MIN({PURCHASE_STATE}),0)
        FROM log_impression i LEFT JOIN log_conversion c ON c.impression_id=i.id
        WHERE i.experiment_key='release-check' AND i.user_id LIKE 'sdk-{mode}-%'""")
    exposures, users, purchases, minimum = map(int, counts.split())
    assert minimum >= 0, "Misattributed SDK conversion"
    return exposures, users, purchases


def local_peak(lib, api, key, sql, rate, seconds, persistent=False, with_segments=False):
    mode = "durable" if persistent else "peak"
    storage = [lib.parent / "prism-peak-store"] if persistent else []
    before = mysql_counters(sql)
    if with_segments:
        storage.append("segments")
    measured = sdk_probe(lib, api, key, mode, rate, seconds, *storage)
    after = mysql_counters(sql)
    measured["mysql_delta"] = {k: after[k] - v for k, v in before.items()}
    rows = sql(f"""SELECT i.user_id, i.variant, i.event_id, {PURCHASE_STATE}
        FROM log_impression i LEFT JOIN log_conversion c ON c.impression_id=i.id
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


def attribution_digest(sql, exclude_live=False):
    rows = sql("""SELECT i.id,i.user_id,i.variant,COALESCE(c.id,0),COALESCE(c.user_id,''),COALESCE(c.variant,''),
                         COALESCE(c.event_name,'') FROM log_impression i LEFT JOIN log_conversion c ON c.impression_id=i.id
                  WHERE i.experiment_key='release-check' """ +
               ("AND i.user_id NOT LIKE 'drill-live-%' " if exclude_live else "") + "ORDER BY i.id,c.id")
    return {"joined_rows": len(rows.splitlines()), "sha256": hashlib.sha256(rows.encode()).hexdigest()}


def snapshot_digest(stream):
    # SHOW CREATE TABLE can make an inherited charset explicit after import. A named utf8mb4
    # collation already implies utf8mb4. Do not rewrite SQL data, keys, defaults or other collations.
    implicit = re.compile(rb"^(  `[a-z0-9_]+` (?:varchar\(\d+\)|text|longtext)) CHARACTER SET utf8mb4 "
                          rb"(?=COLLATE utf8mb4_0900_bin\b)")
    digest = hashlib.sha256()
    stream.seek(0)
    for line in stream:
        if line.startswith(b"-- CHANGE REPLICATION SOURCE TO ") and re.fullmatch(
                rb"-- CHANGE REPLICATION SOURCE TO SOURCE_LOG_FILE='binlog\.\d+', SOURCE_LOG_POS=\d+;\n", line):
            continue
        if line.startswith(b"  `"):
            line = implicit.sub(rb"\1 ", line, count=1)
        digest.update(line)
    return digest.hexdigest()


def seed_recovery(sql, users, key='recovery-history'):
    """Create deterministic, already finalized history outside the live release-check experiment."""
    if not re.fullmatch(r'[a-z0-9-]+', key):
        raise ValueError('Invalid fixture key')
    if not 1 <= users <= 1_000_000:
        raise ValueError("Expected 1 to 1,000,000 synthetic users")
    sql(f"""
        SET time_zone='+00:00';
        SET @start=UTC_TIMESTAMP(6) - INTERVAL 30 DAY;
        START TRANSACTION;
        INSERT INTO experiments (experiment_key,description,goal_event_name,status,configuration_locked)
            VALUES ('{key}','Synthetic history','purchase','ENDED',1);
        SET @e=LAST_INSERT_ID();
        INSERT INTO variants(experiment_id,name,weight) VALUES (@e,'A',50),(@e,'B',50);
        INSERT INTO analysis_plans(experiment_id,control_variant,outcome_hours,lateness_hours,segments_json,
                                    cuped_enabled,created_at,primary_metric,revenue_currency)
            VALUES(@e,'A',168,24,'{{}}',0,@start - INTERVAL 1 DAY,'NET_REVENUE_PER_USER','USD');
        INSERT INTO log_impression (experiment_key,variant,user_id,timestamp,event_id)
            WITH RECURSIVE n(i) AS (SELECT 0 UNION ALL SELECT i+1 FROM n WHERE i<999)
            SELECT '{key}',IF(b.i%2=0,'A','B'),CONCAT('history-',1000*a.i+b.i),
                   TIMESTAMPADD(SECOND,1000*a.i+b.i,@start),UUID()
              FROM n a CROSS JOIN n b WHERE 1000*a.i+b.i < {users};
        INSERT INTO log_conversion(experiment_key,variant,user_id,impression_id,event_name,timestamp,event_id,
                                   amount_minor,currency,refunded_minor)
            SELECT experiment_key,variant,user_id,id,'purchase',timestamp+INTERVAL 1 HOUR,UUID(),3250,'USD',
                   IF(CAST(SUBSTRING(user_id,9) AS UNSIGNED)%25=0,500,0)
              FROM log_impression WHERE experiment_key='{key}' AND CAST(SUBSTRING(user_id,9) AS UNSIGNED)%5=0;
        INSERT INTO revenue_refund(event_id,purchase_id,amount_minor,occurred_at)
            SELECT UUID(),id,refunded_minor,timestamp+INTERVAL 1 HOUR FROM log_conversion
             WHERE experiment_key='{key}' AND refunded_minor>0;
        INSERT INTO event_receipts(event_id,payload_hash,config_version)
            SELECT event_id,SHA2(event_id,256),SHA2('fixture',256) FROM log_impression WHERE experiment_key='{key}'
            UNION ALL SELECT event_id,SHA2(event_id,256),SHA2('fixture',256) FROM log_conversion WHERE experiment_key='{key}'
            UNION ALL SELECT r.event_id,SHA2(r.event_id,256),SHA2('fixture',256) FROM revenue_refund r
                JOIN log_conversion c ON c.id=r.purchase_id WHERE c.experiment_key='{key}';
        INSERT INTO analysis_observations(id,experiment_id,user_id,variant,exposure_id,exposed_at,outcome_ends_at,
                                           matures_at,segments_json,outcome_value,finalized_at)
            SELECT SHA2(CONCAT(@e,':',i.user_id),256),@e,i.user_id,i.variant,i.id,i.timestamp,
                i.timestamp + INTERVAL 168 HOUR,i.timestamp + INTERVAL 192 HOUR,'{{}}',
                IFNULL(c.amount_minor-c.refunded_minor,0),i.timestamp + INTERVAL 193 HOUR
            FROM log_impression i LEFT JOIN log_conversion c ON c.impression_id=i.id
            WHERE i.experiment_key='{key}';
        COMMIT;
    """)
    return {"users": users, "purchases": (users + 4) // 5, "refunds": (users + 24) // 25}


def check_history(sql, expected, key='recovery-history'):
    if not re.fullmatch(r'[a-z0-9-]+', key):
        raise ValueError('Invalid fixture key')
    counts = sql(f"""SELECT COUNT(*), COUNT(c.id), COUNT(r.event_id),
                    COUNT(CASE WHEN o.outcome_value IS NULL OR o.outcome_value<>IFNULL(c.amount_minor-IFNULL(r.amount_minor,0),0)
                        OR (c.id IS NOT NULL AND ({PURCHASE_STATE}<>1 OR c.amount_minor IS NULL
                            OR c.refunded_minor<>IFNULL(r.amount_minor,0))) THEN 1 END)
                  FROM log_impression i JOIN experiments e ON e.experiment_key=i.experiment_key
                  JOIN analysis_observations o ON o.exposure_id=i.id AND o.experiment_id=e.id
                   AND o.variant=i.variant AND o.user_id=i.user_id AND o.finalized_at IS NOT NULL
                  LEFT JOIN log_conversion c ON c.impression_id=i.id
                  LEFT JOIN revenue_refund r ON r.purchase_id=c.id
                  WHERE i.experiment_key='{key}'""")
    assert list(map(int, counts.split())) == [expected["users"], expected["purchases"], expected["refunds"], 0], counts
