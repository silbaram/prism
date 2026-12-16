"""One HTTP stage against the disposable Prism release-check experiment, using loopback only."""
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import json
import random
import sys
import threading
import time
from http.client import HTTPConnection
from urllib.error import HTTPError


class AssignmentBusy(Exception):
    """A documented Prism refusal before any assignment was acknowledged."""


def visitors(scheduled, revisit_percent, stage):
    # A fixed sample avoids coupling every fifth visit (purchase) to the return schedule.
    randomizer = random.Random(stage)
    returns = set(randomizer.sample(range(1, scheduled), scheduled * revisit_percent // 100))
    unique = 0
    for i in range(scheduled):
        if i in returns:
            yield randomizer.randrange(unique)
        else:
            yield unique
            unique += 1


def run(api_port, key, stage, rate, seconds, revisit_percent=0, workers=32):
    prefix = f"peak-{stage}-{rate}-"
    local = threading.local()
    headers = {"Content-Type": "application/json", "X-Prism-Api-Key": key}

    def event(path, payload):
        # One HTTP/1.1 connection per worker. Never replay a POST on an ambiguous disconnect.
        if not hasattr(local, "client"):
            local.client = HTTPConnection("127.0.0.1", api_port, timeout=8)
            stack.callback(local.client.close)
        client = local.client
        try:
            client.request("POST", path, json.dumps(payload).encode(), headers)
            with client.getresponse() as response:
                body = response.read()
                if response.status != 200:
                    if path == "/v1/assign" and response.status == 503 and response.getheader("Retry-After") == "1":
                        try:
                            error = json.loads(body)
                        except ValueError:
                            error = None
                        if isinstance(error, dict) and error.get("code") == "ASSIGNMENT_BUSY":
                            raise AssignmentBusy()
                    raise HTTPError(path, response.status, response.reason, response.headers, None)
                result = json.loads(body)
                assert result["resultCode"] == "0000"
                return result
        except Exception:
            client.close()
            raise

    slots = threading.BoundedSemaphore(workers)
    scheduled = rate * seconds

    def visit(i, user, due):
        try:
            identity = {"experimentKey": "release-check", "userId": prefix + str(user)}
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
    with ExitStack() as stack, ThreadPoolExecutor(max_workers=workers) as pool:
        for i, user in enumerate(visitors(scheduled, revisit_percent, stage)):
            due = start + i / rate
            time.sleep(max(0, due - time.monotonic()))
            if slots.acquire(blocking=False):
                futures.append(pool.submit(visit, i, user, due))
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
