"""M03/M04/M08: intake, issue ledger, schedule and release gate — the production code paths with local fakes."""
import gzip, io, json, os, shutil, struct, subprocess, sys, tempfile, unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from maint import gate, intake, triage

KEY = rsa.generate_private_key(public_exponent=65537, key_size=3072)
DAY = 86_400_000


def seal(lines, head, pub=KEY.public_key()):
    """The phone's batch format (core/DiagBatch.kt), for tests."""
    plain = "\n".join([json.dumps({"batch": head})] + [json.dumps(l) for l in lines]) + "\n"
    h = json.dumps(dict(head, kid="test", alg="RSA-OAEP-256+A256GCM")).encode()
    aes = os.urandom(32); nonce = os.urandom(12)
    wrapped = pub.encrypt(aes, padding.OAEP(mgf=padding.MGF1(hashes.SHA256()), algorithm=hashes.SHA256(), label=None))
    gz = io.BytesIO()
    with gzip.GzipFile(fileobj=gz, mode="wb") as g:
        g.write(plain.encode())
    body = AESGCM(aes).encrypt(nonce, gz.getvalue(), h)
    return b"SMD1" + struct.pack(">H", len(h)) + h + struct.pack(">H", len(wrapped)) + wrapped + nonce + body


def ev(ts, seq, code="breaker.read", level="WARN", build=400, fp=None, session="s1", cat="TUYA"):
    return {"ts": ts, "seq": seq, "level": level, "cat": cat, "code": code, "session": session, "build": build, "app": f"1.0.{build}",
            "fp": fp or f"fp-{code}", "error": {"type": "java.io.IOException", "at": "pk.nisar.solarmaster.X.y:1"}}


class IntakeTest(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp()

    def tearDown(self):
        shutil.rmtree(self.root)

    def test_batches_are_opened_deduplicated_and_rescreened(self):
        t = 1_765_400_000_000
        b1 = seal([ev(t, 1), ev(t + 1, 2), {"ts": t + 2, "seq": 3, "msg": "Bearer abcdefghijklmnopqrstuvwxyz0123"}], {"diag": "abcd1234abcd1234", "critical": False})
        b2 = seal([ev(t + 1, 2), ev(t + 5, 4)], {"diag": "abcd1234abcd1234", "critical": True, "droppedBatches": 2})
        store = intake.Store(self.root)
        s = intake.ingest(store, [("diag-20251210T000000-aaaaaaaaaaaa.smd", b1), ("diag-20251210T003000-bbbbbbbbbbbb-c.smd", b2)], KEY)
        self.assertEqual(s["batches"], 2); self.assertEqual(s["lines"], 3); self.assertEqual(s["duplicate_lines"], 1)
        self.assertEqual(s["dropped_lines"], 1, "a line that still looks like a credential is never stored"); self.assertEqual(s["critical"], 1)
        # The same batches again (a retry or a re-listing): nothing is processed twice.
        s2 = intake.ingest(intake.Store(self.root), [("diag-20251210T000000-aaaaaaaaaaaa.smd", b1)], KEY)
        self.assertEqual(s2["skipped_batches"], 1); self.assertEqual(s2["lines"], 0)
        stored = open(os.path.join(self.root, "diagnostics", "2025-12-10.jsonl")).read()
        self.assertNotIn("abcdefghijklmnopqrstuvwxyz0123", stored)
        self.assertIn("diagnostics-lost", "".join(open(os.path.join(self.root, "diagnostics", f)).read() for f in os.listdir(os.path.join(self.root, "diagnostics"))))

    def test_foreign_altered_and_misnamed_batches_are_rejected(self):
        other = rsa.generate_private_key(public_exponent=65537, key_size=3072)
        good = seal([ev(1, 1)], {"diag": "ab"})
        altered = bytearray(good); altered[-3] ^= 1
        s = intake.ingest(intake.Store(self.root), [("diag-20251210T000000-aaaaaaaaaaaa.smd", seal([ev(1, 1)], {"diag": "ab"}, other.public_key())),
                                                    ("diag-20251210T000001-bbbbbbbbbbbb.smd", bytes(altered)), ("../../etc/passwd", good)], KEY)
        self.assertEqual(s["rejected_batches"], 3); self.assertEqual(s["lines"], 0)


class LedgerTest(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp()
        os.makedirs(os.path.join(self.root, "diagnostics")); os.makedirs(os.path.join(self.root, "ledger"))

    def tearDown(self):
        shutil.rmtree(self.root)

    def write(self, rows, day="2025-12-10"):
        with open(os.path.join(self.root, "diagnostics", f"{day}.jsonl"), "a") as f:
            for r in rows:
                f.write(json.dumps(r) + "\n")

    def test_an_issue_is_investigated_once_and_reopened_only_if_it_recurs_after_the_fix(self):
        t0 = 1_765_400_000_000
        self.write([ev(t0, 1), ev(t0 + 10, 2), ev(t0 + 20, 3, code="slow", level="ERROR")])
        l = triage.update(self.root, now_ms=t0 + 100)
        self.assertEqual([fp for fp, _ in triage.queue(l)], ["fp-slow", "fp-breaker.read"])
        triage.record(self.root, "fp-breaker.read", "investigating", now_ms=t0 + 200)
        triage.record(self.root, "fp-breaker.read", "fix-proposed", pr="https://github.com/x/y/pull/1", now_ms=t0 + 300)
        l = triage.update(self.root, now_ms=t0 + 400)
        self.assertEqual([fp for fp, _ in triage.queue(l)], ["fp-slow"], "never investigated twice")
        triage.record(self.root, "fp-breaker.read", "fixed", build=401, now_ms=t0 + 500)
        self.write([ev(t0 + 600, 4, build=400)])          # an old build still reporting: not a recurrence
        self.assertEqual(triage.update(self.root, now_ms=t0 + 700)["issues"]["fp-breaker.read"]["state"], "FIXED")
        self.write([ev(t0 + 800, 5, build=401)])          # the fixed build: it came back
        l = triage.update(self.root, now_ms=t0 + 900)
        self.assertEqual(l["issues"]["fp-breaker.read"]["state"], "RECURRING")
        self.assertIn("fp-breaker.read", [fp for fp, _ in triage.queue(l)])
        self.assertIn("fp-breaker.read", open(os.path.join(self.root, "ledger", "queue.md")).read())

    def test_failed_fixes_stop_after_two_attempts(self):
        self.write([ev(1_765_400_000_000, 1)])
        triage.update(self.root, now_ms=1_765_400_000_100)
        self.assertEqual(triage.record(self.root, "fp-breaker.read", "fix-failed", "CI failed")["state"], "NEW")
        self.assertEqual(triage.record(self.root, "fp-breaker.read", "fix-failed", "CI failed again")["state"], "NEEDS_OWNER")
        self.assertEqual(triage.queue(triage.update(self.root, now_ms=1_765_400_000_200)), [])
        with self.assertRaises(ValueError):
            triage.record(self.root, "fp-breaker.read", "fixed")      # a fix needs its build

    def test_schedule_six_hourly_for_fifteen_days_then_daily_when_stable(self):
        t0 = 1_765_400_000_000
        self.write([{"ts": t0, "seq": 1, "level": "INFO", "code": "start", "session": "s"}])
        self.assertEqual(triage.update(self.root, now_ms=t0 + 3 * DAY)["schedule"]["every"], "6h")
        self.assertEqual(triage.update(self.root, now_ms=t0 + 16 * DAY)["schedule"]["every"], "24h")
        self.write([ev(t0 + 15 * DAY, 2, code="db", level="ERROR")], day="2025-12-25")
        self.assertEqual(triage.update(self.root, now_ms=t0 + 16 * DAY)["schedule"]["every"], "6h", "recent unresolved error keeps 6 h")
        triage.record(self.root, "fp-db", "fixed", build=402, now_ms=t0 + 16 * DAY)
        self.assertEqual(triage.update(self.root, now_ms=t0 + 17 * DAY)["schedule"]["every"], "24h")


class GateTest(unittest.TestCase):
    def ev(self, files, added=(), trees=None):
        return gate.evaluate(None, None, files=files, added=list(added), trees=trees or {})

    def test_routine_fix_with_test_is_eligible(self):
        v = self.ev([("app/src/main/java/pk/nisar/solarmaster/data/LoadRepository.kt", 12), ("app/src/test/java/pk/nisar/solarmaster/LoadTest.kt", 30)],
                    ["val x = y ?: 0"])
        self.assertTrue(v["routine"], v)

    def test_safety_authority_security_ci_and_dependencies_need_the_owner(self):
        for path in ["app/src/main/java/pk/nisar/solarmaster/core/CommandInterlocks.kt", "app/src/main/java/pk/nisar/solarmaster/service/SimController.kt",
                     "server/authority.js", "app/src/main/java/pk/nisar/solarmaster/data/Store.kt", "app/src/main/java/pk/nisar/solarmaster/data/Updater.kt",
                     "app/build.gradle.kts", "server/package.json", ".github/workflows/build.yml", "tools/maintenance/maint/gate.py",
                     "app/src/main/java/pk/nisar/solarmaster/core/Diagnostics.kt"]:
            v = self.ev([(path, 2), ("app/src/test/java/pk/nisar/solarmaster/T.kt", 5)])
            self.assertFalse(v["routine"], path)
        v = self.ev([("app/src/main/java/pk/nisar/solarmaster/ui/Home.kt", 2), ("app/src/test/java/X.kt", 2)], ["if (overVoltage) relayOff()"])
        self.assertFalse(v["routine"]); self.assertIn("safety", " ".join(v["reasons"]))

    def test_no_test_or_too_large_is_not_routine(self):
        self.assertFalse(self.ev([("app/src/main/java/pk/nisar/solarmaster/ui/Home.kt", 2)])["routine"])
        self.assertFalse(self.ev([(f"app/src/main/java/a/F{i}.kt", 30) for i in range(20)] + [("server/test/x.test.js", 1)])["routine"])

    def test_a_rollback_to_a_released_tree_is_routine(self):
        # gate.evaluate resolves the head tree through git; here the head is this repository's HEAD.
        head_tree = subprocess.run(["git", "-C", gate.ROOT, "rev-parse", "HEAD^{tree}"], capture_output=True, text=True).stdout.strip()
        v = gate.evaluate("HEAD", "HEAD", files=[("app/src/main/java/pk/nisar/solarmaster/core/CommandInterlocks.kt", 50)], added=["actuator"],
                          trees={head_tree: "v1.0.300"})
        self.assertTrue(v["routine"]); self.assertEqual(v["rollback"], "v1.0.300")


class WorkflowPolicyTest(unittest.TestCase):
    """Failed CI, unattended publication and who may act: the release machinery's own conditions."""
    WF = os.path.join(gate.ROOT, ".github", "workflows")

    def load(self, name):
        import yaml  # PyYAML ships with the GitHub runner image; skip locally if missing
        with open(os.path.join(self.WF, name)) as f:
            return yaml.safe_load(f)

    def setUp(self):
        try:
            import yaml  # noqa: F401
        except ImportError:
            self.skipTest("PyYAML not installed")

    def test_nothing_is_published_after_failed_ci_or_without_the_owner_policy(self):
        w = self.load("maintenance-release.yml")
        job = w["jobs"]["release"]
        self.assertIn("conclusion == 'success'", job["if"])
        steps = {st.get("name"): st for st in job["steps"]}
        self.assertIn("vars.MAINTENANCE_AUTOPUBLISH", steps["Owner policy"]["run"])
        self.assertIn('[ "$head" = "$SHA" ]', steps["Pull request, tested commit and freshness"]["run"], "only the exact tested commit")
        self.assertIn("--is-ancestor origin/main", steps["Pull request, tested commit and freshness"]["run"], "merged tree = tested tree")
        merge = steps["Merge and release"]
        for cond in ("steps.g.outputs.routine == 'true'", "steps.t.outputs.go == 'true'"):
            self.assertIn(cond, merge["if"])
        self.assertIn("--match-head-commit", merge["run"])
        checkout = [st for st in job["steps"] if "actions/checkout" in str(st.get("uses"))][0]
        self.assertEqual(checkout["with"]["ref"], "main", "the gate runs from main, never from the change itself")

    def test_the_gate_runs_from_the_base_branch_and_rollback_needs_the_owner_or_the_policy(self):
        g = self.load("maintenance-gate.yml")["jobs"]["gate"]["steps"][0]
        self.assertEqual(g["with"]["ref"], "${{ github.base_ref }}")
        r = self.load("maintenance-rollback.yml")["jobs"]["rollback"]["steps"][0]["run"]
        self.assertIn("github.repository_owner", r); self.assertIn("MAINTENANCE_AUTOPUBLISH", r)

    def test_the_release_build_only_publishes_on_main_when_the_app_changed(self):
        b = self.load("build.yml")["jobs"]["build"]["steps"]
        rel = [st for st in b if "action-gh-release" in str(st.get("uses"))][0]
        self.assertIn("refs/heads/main", rel["if"]); self.assertIn("steps.need.outputs.release == 'true'", rel["if"])


if __name__ == "__main__":
    unittest.main()
