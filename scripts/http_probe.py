"""One HTTP stage against the disposable Prism release-check experiment, using loopback only."""
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import json
import sys
import threading
import time
import urllib.request


def run(api_port, key, stage, rate, seconds):
    prefix = f"peak-{stage}-{rate}-"
    client = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def event(path, payload):
        request = urllib.request.Request(f"http://127.0.0.1:{api_port}" + path, json.dumps(payload).encode(),
                                         {"Content-Type": "application/json"})
        request.add_unredirected_header("X-Prism-Api-Key", key)
        with client.open(request, timeout=8) as response:
            result = json.load(response)
            assert response.status == 200 and result["resultCode"] == "0000"
            return result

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
    failures = Counter(type(f.exception()).__name__ for f in futures if f.exception())
    done = [f.result() for f in futures if not f.exception()]
    return dict(elapsed=elapsed, done=done, failures=failures, dropped_by_second=dropped_by_second)


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Traffic probe requires assertions")
    json.dump(run(**json.load(sys.stdin)), sys.stdout)
