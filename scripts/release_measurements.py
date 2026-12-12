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


def peak_traffic(event, sql, rates, seconds):
    results = []
    for i in range(40):
        event("/v1/assign", {"experimentKey": "release-check", "userId": f"warmup-{i}"})
    for rate in rates:
        prefix = f"peak-{rate}-"
        slots = threading.BoundedSemaphore(32)
        scheduled = rate * seconds

        def visit(i, due):
            try:
                identity = {"experimentKey": "release-check", "userId": prefix + str(i)}
                assignment = event("/v1/assign", identity)
                variant = assignment["variant"]
                latency = (time.monotonic() - due) * 1000
                assert assignment["userId"] == identity["userId"] and variant in ("A", "B")
                if i % 5 == 0:
                    event("/v1/conversions/exposure", dict(identity, eventName="purchase", variant=variant,
                                                           impressionId=assignment["remoteImpressionId"]))
                return variant, latency, i % 5 == 0, identity["userId"], assignment["remoteImpressionId"]
            finally:
                slots.release()

        futures = []
        start = time.monotonic()
        with ThreadPoolExecutor(max_workers=32) as pool:
            for i in range(scheduled):
                due = start + i / rate
                time.sleep(max(0, due - time.monotonic()))
                if slots.acquire(blocking=False):
                    futures.append(pool.submit(visit, i, due))
        elapsed = time.monotonic() - start
        failures = Counter(type(f.exception()).__name__ for f in futures if f.exception())
        done = [f.result() for f in futures if not f.exception()]
        latencies = sorted(sample[1] for sample in done)
        def percentile(p):
            return round(latencies[math.ceil(p * len(latencies)) - 1], 2) if latencies else None
        readback = sql(f"""SELECT i.variant, i.user_id, i.id, c.id IS NOT NULL
            FROM log_impression i LEFT JOIN log_conversion c ON c.impression_id=i.id
            AND c.user_id=i.user_id AND c.variant=i.variant AND c.experiment_key=i.experiment_key AND c.event_name='purchase'
            WHERE i.experiment_key='release-check' AND i.user_id LIKE '{prefix}%'""")
        observed = readback.splitlines()
        expected = [f"{v}\t{user}\t{impression}\t{int(bought)}" for v, _, bought, user, impression in done]
        saved = [row.split("\t") for row in observed]
        counts = {v: (sum(a == v for a, *_ in saved), len({u for a, u, *_ in saved if a == v}),
                      sum(int(bought) for a, _, _, bought in saved if a == v)) for v in {row[0] for row in saved}}
        errors = scheduled - len(done)
        result = dict(target_rps=rate, seconds=seconds, scheduled=scheduled, completed=len(done),
                      successful_rps=round(len(done) / elapsed, 2), dropped=scheduled-len(futures),
                      errors=dict(failures), error_percent=round(100 * errors / scheduled, 4),
                      p50_ms=percentile(.50), p95_ms=percentile(.95), p99_ms=percentile(.99),
                      direct_db_matches=sorted(observed) == sorted(expected), persisted=counts)
        print("Peak", json.dumps(result), flush=True)
        results.append(result)
    return results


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
    measured = sdk_probe(lib, api, key, mode, rate, seconds, *storage)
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
