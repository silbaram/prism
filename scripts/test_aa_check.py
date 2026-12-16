import unittest

from aa_check import check_results, collect


class AaCheckTests(unittest.TestCase):
    def test_independent_two_proportion_check_accepts_a_realistic_false_positive(self):
        groups = {"A": dict(users=100, buyers=10, purchases=11), "B": dict(users=100, buyers=30, purchases=33)}
        events = ('<td data-label="변형">A</td><td>100</td><td>10</td><td>11</td>'
                  '<td>B</td><td>100</td><td>30</td><td>33</td>')
        detail = "SRM · PASS p = 1.0 · 경고 기준 자유도 = 1 · p = 4.06952017444959E-4"
        result = check_results(groups, detail, events)
        self.assertAlmostEqual(result["difference_pp"], 20)
        self.assertLess(result["conversion_p"], 0.05)
        for bad in (detail.replace("1.0", "0.1"), detail.replace("E-4", "E-5"), detail.replace("PASS", "MISMATCH")):
            with self.assertRaises(AssertionError):
                check_results(groups, bad, events)
        with self.assertRaisesRegex(AssertionError, "metrics differ"):
            check_results(groups, detail, events.replace("33", "30"))

    def test_aa_reconciles_individual_exposures_and_counts_repeat_buyers_once(self):
        impressions, conversions = [], []
        seen = set()

        def event(path, payload):
            user = payload["userId"]
            index = int(user.split("-")[1])
            arm = "AB"[index % 2]
            if path == "/v1/assign":
                # The fixture schedules each user's visits sequentially.
                exposure = index * 2 + 1 + int(user in seen)
                seen.add(user)
                impressions.append(f"{user}\t{arm}\t{exposure}")
                return dict(userId=user, variant=arm, remoteImpressionId=exposure)
            conversions.append(f"{user}\t{arm}\t{payload['impressionId']}\tpurchase")

        def sql(query):
            return "\n".join(impressions if "log_impression" in query else conversions)

        groups = collect(event, sql)
        self.assertEqual(groups["A"], dict(users=500, buyers=100, purchases=115))
        self.assertEqual(groups["B"], dict(users=500, buyers=100, purchases=114))
        self.assertEqual(len(impressions), 1143)

        def wrong_id(query):
            return sql(query).replace("aa-0\tA\t1\tpurchase", "aa-0\tA\t2\tpurchase")

        impressions.clear()
        conversions.clear()
        seen.clear()
        with self.assertRaisesRegex(AssertionError, "purchase attribution"):
            collect(event, wrong_id)
