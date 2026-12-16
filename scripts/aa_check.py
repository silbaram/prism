"""Fixed 50/50 A/A fixture for the disposable release installation."""
from concurrent.futures import ThreadPoolExecutor
import math
import re


def collect(event, sql):
    def visit(index):
        user = f"aa-{index}"
        identity = dict(experimentKey="release-check", userId=user)
        # Outcome and return schedule do not depend on the assigned variant.
        purchase = index % 5 == 0
        exposures = []
        for _ in range(2 if index % 7 == 0 else 1):
            assignment = event("/v1/assign", identity)
            variant = assignment["variant"]
            impression = assignment["remoteImpressionId"]
            assert assignment["userId"] == user and variant in ("A", "B")
            if purchase:
                event("/v1/conversions/exposure", dict(identity, eventName="purchase", variant=variant,
                                                       impressionId=impression))
            exposures.append((user, variant, impression, purchase))
        assert exposures[0][1] == exposures[-1][1], "A/A variant changed on return"
        return exposures

    with ThreadPoolExecutor(max_workers=8) as workers:
        visits = list(workers.map(visit, range(1000)))
    exposures = [row for history in visits for row in history]
    expected = [f"{user}\t{variant}\t{impression}" for user, variant, impression, _ in exposures]
    purchases = [f"{user}\t{variant}\t{impression}\tpurchase"
                 for user, variant, impression, bought in exposures if bought]
    observed = sql("SELECT user_id,variant,id FROM log_impression WHERE experiment_key='release-check'")
    converted = sql("SELECT user_id,variant,impression_id,event_name FROM log_conversion WHERE experiment_key='release-check'")
    assert sorted(observed.splitlines()) == sorted(expected), "A/A exposure attribution differs from API"
    assert sorted(converted.splitlines()) == sorted(purchases), "A/A purchase attribution differs from API"

    groups = {}
    for arm in ("A", "B"):
        users = [history for history in visits if history[0][1] == arm]
        groups[arm] = dict(users=len(users), buyers=sum(history[0][3] for history in users),
                           purchases=sum(len(history) for history in users if history[0][3]))
    return groups


def check_results(groups, detail, events):
    for arm, counts in groups.items():
        cells = [arm, counts["users"], counts["buyers"], counts["purchases"]]
        row = r"\s*".join(rf"<td(?:\s+[^>]*)?>{cell}</td>" for cell in cells)
        assert re.search(row, events), f"A/A event metrics differ for {arm}"

    # Independent closed forms for a 50/50 split and two-sided pooled proportion test.
    a, b = groups["A"], groups["B"]
    n, m = a["users"], b["users"]
    srm = math.erfc(abs(n - m) / math.sqrt(2 * (n + m)))
    assert srm >= 0.0005 and "SRM · PASS" in detail, "A/A sample ratio mismatch"
    pooled = (a["buyers"] + b["buyers"]) / (n + m)
    delta = b["buyers"] / m - a["buyers"] / n
    se = math.sqrt(pooled * (1 - pooled) * (1 / n + 1 / m))
    conversion = math.erfc(abs(delta) / (math.sqrt(2) * se))
    for pattern, expected in ((r"p = ([0-9.Ee+-]+) · 경고 기준", srm),
                              (r"자유도 = 1 · p = ([0-9.Ee+-]+)", conversion)):
        value = re.search(pattern, detail)
        assert value and math.isclose(float(value[1]), expected, rel_tol=1e-9, abs_tol=1e-12), \
            f"A/A Admin probability missing or inconsistent with {expected}"
    # A nominal p < .05 is possible even with identical treatments.
    return dict(srm_p=srm, conversion_p=conversion, difference_pp=delta * 100)
