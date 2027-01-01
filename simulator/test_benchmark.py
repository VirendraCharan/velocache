import importlib.util
import os
import sys
import unittest
from unittest.mock import patch


MODULE_PATH = os.path.join(os.path.dirname(__file__), "run_benchmark.py")
SPEC = importlib.util.spec_from_file_location("run_benchmark", MODULE_PATH)
benchmark = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(benchmark)

SIMULATOR_PATH = os.path.join(os.path.dirname(__file__), "simulator.py")
SIMULATOR_SPEC = importlib.util.spec_from_file_location(
    "simulator", SIMULATOR_PATH
)
simulator = importlib.util.module_from_spec(SIMULATOR_SPEC)
SIMULATOR_SPEC.loader.exec_module(simulator)


class BenchmarkTests(unittest.TestCase):
    def test_reset_deletes_only_exact_tenant_keys(self):
        tenants = ["A*", "a*", "café", "cafe\u0301", "team:1"]
        with patch.object(benchmark, "run_command", return_value="3") as run:
            reset = benchmark.reset_cache_state("repo", tenants)
        self.assertFalse(reset["globalFlushDb"])
        self.assertEqual(15, reset["deletedKeys"])
        self.assertEqual(5, run.call_count)
        for tenant, call in zip(tenants, run.call_args_list):
            command = call.args[0]
            self.assertNotIn("FLUSHDB", command)
            self.assertNotIn("--scan", command)
            expected = {f"velocache:cache-v2:{tenant.encode().hex()}:2f6170692f64617461"}
            for route in ("/api/data", "/api/track"):
                expected.add(f"velocache:ratelimit-v2:tenant:{tenant.encode().hex()}:{route.encode().hex()}")
                expected.add(f"velocache:traffic-v2:{tenant.encode().hex()}:{route.encode().hex()}")
            self.assertEqual(expected, set(command[command.index("DEL") + 1:]))

    def test_token_is_used_unchanged_as_a_bearer_credential(self):
        token = "fixture.header.signature"
        response = type("Response", (), {"status_code": 200, "text": token})()
        base = "http://127.0.0.1:18080"
        with patch.object(simulator.requests, "post", return_value=response) as post:
            credential = simulator.get_token(base, "fixture-secret", "Team:é")
            self.assertEqual(token, credential)
            post.assert_called_once_with(
                base + "/api/dev/token", headers={"X-Dev-Secret": "fixture-secret"},
                params={"tenantId": "Team:é"}, timeout=simulator.REQUEST_TIMEOUT_SECONDS,
            )
        with patch.object(simulator.requests, "get", return_value=response) as get:
            self.assertEqual(200, simulator.read_data(base, "Team:é", credential, "/api/data", "", "")[0])
            self.assertEqual({"Authorization": "Bearer " + token}, get.call_args.kwargs["headers"])

    def test_warming_state_response_is_verified(self):
        response = type(
            "Response",
            (),
            {
                "raise_for_status": lambda self: None,
                "json": lambda self: {"warmingEnabled": False},
            },
        )()
        with patch.object(benchmark.requests, "post", return_value=response):
            with self.assertRaises(RuntimeError):
                benchmark.set_warming("http://loopback", "ops", True)

    def test_statuses_and_latency_only_count_valid_200_data(self):
        counters = simulator.empty_results()
        for status in (200, 429, 500, None):
            simulator.record_result(counters["data"], status)
        self.assertEqual(counters["data"]["successful200"], 1)
        self.assertEqual(counters["data"]["refused429"], 1)
        self.assertEqual(counters["data"]["otherStatusErrors"], 1)
        self.assertEqual(counters["data"]["transportErrors"], 1)
        self.assertTrue(
            benchmark.latency_metrics([10, 20])["insufficientData"]
        )
        self.assertEqual(
            20,
            benchmark.latency_metrics([10, 20, 30])["p50Ms"],
        )

    def test_validate_simulator_result_accepts_matching_shape(self):
        benchmark.validate_simulator_result(
            {
                "latencies": [10.25, 20.5],
                "requestAccounting": {
                    "data": {"successful200": 2},
                },
            }
        )

    def test_validate_simulator_result_rejects_missing_or_mismatched_shape(self):
        with self.assertRaisesRegex(RuntimeError, "missing top-level latencies"):
            benchmark.validate_simulator_result(
                {"requestAccounting": {"data": {"successful200": 1}}}
            )
        with self.assertRaisesRegex(RuntimeError, "latency shape mismatch"):
            benchmark.validate_simulator_result(
                {
                    "latencies": [10.25],
                    "requestAccounting": {
                        "data": {"successful200": 2},
                    },
                }
            )

    def test_simulator_uses_supplied_base_url(self):
        response = type("Response", (), {"status_code": 200})()
        with patch.object(simulator.requests, "post", return_value=response) as post:
            simulator.send_traffic(
                "http://127.0.0.1:18080",
                "tenant",
                "token",
                "/api/data",
            )
        self.assertTrue(
            post.call_args.args[0].startswith("http://127.0.0.1:18080/")
        )

    def test_normal_configurations_do_not_start_simulated_outages(self):
        with open(MODULE_PATH, encoding="utf-8") as source_file:
            source = source_file.read()
        self.assertNotIn("kill-redis", source)
        self.assertNotIn("start_simulated_outage", source)

    def test_evidence_code_does_not_write_environment_values(self):
        with open(MODULE_PATH, encoding="utf-8") as source_file:
            source = source_file.read()
        self.assertNotIn('os.environ.items()', source)
        self.assertNotIn('os.environ["VELOCACHE_OPS_KEY"]', source.split("benchmark = {", 1)[-1])

    def test_benchmark_argument_validation(self):
        with patch.object(sys, "argv", ["run_benchmark.py", "--warmup", "-1"]):
            with self.assertRaises(SystemExit):
                benchmark.parse_args("repo")


if __name__ == "__main__":
    unittest.main()
