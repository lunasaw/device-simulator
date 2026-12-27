"""Negative controls deliberately keep schema-valid but semantically incompatible pairs."""
import copy
import unittest

from check_apifox import MOCK, SPEC, equal
from check_peer_examples import check_peer_examples


class ReviewGuards(unittest.TestCase):
    def setUp(self):
        self.spec = {"paths": {path: {verb: {
            "operationId": op["operationId"],
            "x-ds-request-examples": copy.deepcopy(op.get("x-ds-request-examples", {}))
        } for verb, op in methods.items()} for path, methods in SPEC["paths"].items()}}
        self.cases = copy.deepcopy(MOCK["cases"])
        check_peer_examples(self.spec, self.cases)

    def body(self, name):
        return self.cases["ds.v2." + name]["body"]

    def requests(self, name):
        return next(op["x-ds-request-examples"] for route in self.spec["paths"].values()
                    for op in route.values() if op["operationId"] == name)

    def reject(self):
        with self.assertRaises(ValueError):
            check_peer_examples(self.spec, self.cases)

    def test_parallel_reversal(self):
        for key in ("C3", "C4", "C5", "C6", "C7b"):
            with self.subTest(key=key):
                pair = self.body("labView." + key)["pair"]
                matched = self.requests("openLab")[key]
                previous = copy.deepcopy(pair)
                pair["initiator"], pair["responder"] = pair["responder"], pair["initiator"]
                matched["pair"] = copy.deepcopy(pair)
                try:
                    self.reject()
                finally:
                    matched["pair"] = previous
                    self.body("labView." + key)["pair"] = previous

    def test_expired_reactivated(self):
        self.body("registrations.expiredLease")["items"][0]["state"]["state"] = "REGISTERED"
        self.reject()

    def test_substituted_active_secret(self):
        peer = self.body("peer.pendingCredential")
        peer["active"] = peer["saved"]
        self.reject()

    def test_empty_grant_replaced_with_implicit_all(self):
        self.requests("createPeer")["twoUppers"]["uppers"][1].pop("grants")
        self.reject()

    def test_different_upper(self):
        self.requests("createPeer")["saveLease"]["upperPeerId"] = "P2"
        self.reject()

    def test_failed_sender(self):
        self.body("session.inbound")["stages"][1]["state"] = "FAILED"
        self.reject()

    def test_unrelated_decoder(self):
        self.body("timeline.decoder")["items"][1]["runId"] = "old"
        self.reject()

    def test_unreleased_reader(self):
        self.body("preview.releasedReader")["state"] = "READY"
        self.reject()

    def test_json_type_confusion(self):
        for original, altered in ((False, 0), (True, 1), (0, False), (1, True)):
            with self.subTest(original=original), self.assertRaises(ValueError):
                equal({"outer": [{"inner": original}]}, {"outer": [{"inner": altered}]}, "types")


class ClasspathParity(unittest.TestCase):
    def test_drift_is_rejected_before_example_validation(self):
        import tempfile
        import verify
        from pathlib import Path
        with tempfile.TemporaryDirectory() as tmp:
            changed = Path(tmp) / "openapi.json"
            changed.write_bytes((verify.ROOT / "openapi.json").read_bytes() + b"\n")
            with self.assertRaisesRegex(ValueError, "runtime OpenAPI"):
                verify.check_runtime_resource(changed)


if __name__ == "__main__":
    unittest.main()
