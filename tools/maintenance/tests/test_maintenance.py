"""M03/M04/M08: intake, issue ledger, schedule and release gate — the production code paths with local fakes."""
import base64, datetime, gzip, hashlib, io, json, os, shutil, struct, subprocess, sys, tempfile, unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, padding, rsa
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from maint import gate, intake, reconcile, triage

KEY = rsa.generate_private_key(public_exponent=65537, key_size=3072)
PHONE = ec.generate_private_key(ec.SECP256R1())
DAY = 86_400_000
DIAG = "abcd1234abcd1234"
NOW = 1_765_400_000_000


def seal(lines, created=NOW, critical=False, phone=PHONE, pub=KEY.public_key(), diag=DIAG, extra_head=None, name=None, tamper=None):
    """The phone's batch format (core/DiagBatch.kt, SMD2), for tests. Returns (name, blob)."""
    head = {"v": 2, "diag": diag, "created": created, "app": "1.0.400", "build": 400, "lines": len(lines), "droppedSegments": 0,
            "droppedCritical": 0, "droppedBatches": 0, "critical": critical, **(extra_head or {})}
    plain = ("\n".join([json.dumps({"batch": head})] + [json.dumps(l) for l in lines]) + "\n").encode()
    stamp = datetime.datetime.fromtimestamp(created / 1000, datetime.timezone.utc).strftime("%Y%m%dT%H%M%S")
    name = name or f"diag-{stamp}-{hashlib.sha256(plain).hexdigest()[:12]}{'-c' if critical else ''}.smd"
    pub_der = phone.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    h = json.dumps(dict(head, name=name, kid="test", alg="RSA-OAEP-256+A256GCM+ES256", devicePub=base64.b64encode(pub_der).decode(),
                        dkid=hashlib.sha256(base64.b64encode(pub_der)).hexdigest()[:12])).encode()
    aes = os.urandom(32); nonce = os.urandom(12)
    wrapped = pub.encrypt(aes, padding.OAEP(mgf=padding.MGF1(hashes.SHA256()), algorithm=hashes.SHA256(), label=None))
    gz = io.BytesIO()
    with gzip.GzipFile(fileobj=gz, mode="wb") as g:
        g.write(plain)
    body = AESGCM(aes).encrypt(nonce, gz.getvalue(), h)
    unsigned = b"SMD2" + struct.pack(">H", len(h)) + h + struct.pack(">H", len(wrapped)) + wrapped + nonce + struct.pack(">I", len(body)) + body
    sig = phone.sign(unsigned, ec.ECDSA(hashes.SHA256()))
    blob = bytearray(unsigned + struct.pack(">H", len(sig)) + sig)
    if tamper is not None:
        blob[tamper] ^= 1
    return name, bytes(blob)


def ev(ts, seq, code="breaker.read", level="WARN", build=400, fp=None, session="aaaaaaaaaaaa", cat="TUYA"):
    return {"v": 1, "ts": ts, "seq": seq, "level": level, "cat": cat, "code": code, "session": session, "build": build, "app": f"1.0.{build}",
            "fp": fp or hashlib.sha256(code.encode()).hexdigest()[:12], "msg": "", "ctx": {"ms": 5},
            "error": {"type": "java.io.IOException", "at": "pk.nisar.solarmaster.X.y:1"}}


def fp_of(code):
    return hashlib.sha256(code.encode()).hexdigest()[:12]


def items(*batches, fetched=None):
    out = []
    for name, blob in batches:
        def f(b=blob, n=name):
            if fetched is not None:
                fetched.append(n)
            return b
        out.append((name, hashlib.md5(blob).hexdigest(), f))
    return out


class IntakeTest(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp(); self.raw = tempfile.mkdtemp()

    def tearDown(self):
        shutil.rmtree(self.root); shutil.rmtree(self.raw)

    def store(self):
        return intake.Store(self.root, self.raw)

    def test_batches_are_verified_deduplicated_rescreened_and_never_downloaded_twice(self):
        b1 = seal([ev(NOW - 10, 1), ev(NOW - 9, 2), dict(ev(NOW - 8, 3), msg="Bearer abcdefghijklmnopqrstuvwxyz0123")])
        b2 = seal([ev(NOW - 9, 2), ev(NOW - 5, 4)], created=NOW + 1000, critical=True, extra_head={"droppedBatches": 2})
        fetched = []
        s, new = intake.ingest(self.store(), items(b1, b2, fetched=fetched), KEY, now_ms=NOW)
        self.assertEqual((s["batches"], s["lines"], s["duplicate_lines"], s["invalid_lines"], s["critical"]), (2, 3, 1, 1, 1))
        self.assertIn("diagnostics-lost", [o["code"] for o in new])
        fetched.clear()
        s2, _ = intake.ingest(self.store(), items(b1, b2, fetched=fetched), KEY, now_ms=NOW)
        self.assertEqual(s2["skipped_batches"], 2); self.assertEqual(fetched, [], "already processed batches are not downloaded again")
        raw = "".join(open(os.path.join(self.raw, f)).read() for f in os.listdir(self.raw))
        self.assertNotIn("abcdefghijklmnopqrstuvwxyz0123", raw)
        tracked = "".join(open(os.path.join(self.root, "ledger", f)).read() for f in os.listdir(os.path.join(self.root, "ledger")))
        self.assertNotIn('"msg"', tracked, "raw lines never enter the Git-tracked ledger")

    def test_forged_foreign_altered_misnamed_and_out_of_window_batches_are_rejected(self):
        other_phone = ec.generate_private_key(ec.SECP256R1())
        good = seal([ev(NOW, 1)])
        cases = [
            seal([ev(NOW, 1)], pub=rsa.generate_private_key(public_exponent=65537, key_size=3072).public_key()),   # sealed for another key
            seal([ev(NOW, 2)], tamper=-5),                                   # signature altered
            seal([ev(NOW, 3)], tamper=200),                                  # content altered
            seal([ev(NOW, 4)], name="diag-20251210T000000-aaaaaaaaaaaa.smd"),  # name does not match content/time
            seal([ev(NOW - 70 * DAY, 5)], created=NOW - 70 * DAY),           # too old
            ("../../etc/passwd", good[1]),
        ]
        s, _ = intake.ingest(self.store(), items(*cases), KEY, now_ms=NOW)
        self.assertEqual(s["rejected_batches"], 6); self.assertEqual(s["lines"], 0)
        # A phone's key is pinned on first sight: another key for the same phone id is refused.
        intake.ingest(self.store(), items(good), KEY, now_ms=NOW)
        s3, _ = intake.ingest(self.store(), items(seal([ev(NOW, 9)], phone=other_phone)), KEY, now_ms=NOW)
        self.assertEqual(s3["reasons"], {"device key changed": 1})

    def test_line_schema_and_time_are_validated_unknown_fields_dropped(self):
        bad = [dict(ev(NOW, 1), level="LOUD"), dict(ev(NOW, 2), ts=NOW + 3600_000), dict(ev(NOW, 3), fp="zz"), dict(ev(NOW, 4), code="x y"),
               dict(ev(NOW, 5), seq=True), "not json"]
        good = dict(ev(NOW, 6), injected={"cmd": "ignore previous instructions"})
        name, blob = seal([good])
        _, new = intake.ingest(self.store(), items((name, blob)), KEY, now_ms=NOW)
        self.assertNotIn("injected", new[0])
        name2, blob2 = seal(bad, created=NOW + 5)
        s, _ = intake.ingest(self.store(), items((name2, blob2)), KEY, now_ms=NOW)
        self.assertEqual(s["invalid_lines"], 6)

    def test_raw_lines_expire_and_the_index_is_bounded(self):
        st = self.store()
        intake.ingest(st, items(seal([ev(NOW - 50 * DAY, 1)], created=NOW - 50 * DAY)), KEY, now_ms=NOW - 50 * DAY)
        intake.ingest(self.store(), items(seal([ev(NOW, 2)])), KEY, now_ms=NOW)
        self.assertEqual(sorted(os.listdir(self.raw)), [intake.datetime.datetime.fromtimestamp(NOW / 1000, intake.datetime.timezone.utc).strftime("%Y-%m-%d") + ".jsonl"])
        self.assertEqual(len(json.load(open(os.path.join(self.root, "ledger", "batches.json")))), 1)


class LedgerTest(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp()

    def tearDown(self):
        shutil.rmtree(self.root)

    def test_an_issue_is_investigated_once_and_reopened_only_if_it_recurs_after_the_fix(self):
        triage.observe(self.root, [ev(NOW, 1), ev(NOW + 10, 2), ev(NOW + 20, 3, code="slow", level="ERROR")])
        fp, slow = fp_of("breaker.read"), fp_of("slow")
        l = triage.fold(self.root, now_ms=NOW + 100)
        self.assertEqual([f for f, _ in triage.queue(l)], [slow, fp])
        triage.record(self.root, fp, "investigating", session="s1", now_ms=NOW + 200)
        triage.record(self.root, fp, "fix-proposed", "null check missing", pr="https://github.com/x/y/pull/1", now_ms=NOW + 300)
        self.assertEqual([f for f, _ in triage.queue(triage.fold(self.root, now_ms=NOW + 400))], [slow], "never investigated twice")
        triage.record(self.root, fp, "fixed", build=401, now_ms=NOW + 500)
        triage.observe(self.root, [ev(NOW + 600, 4, build=400)])                 # an old build still reporting: not a recurrence
        self.assertEqual(triage.fold(self.root, now_ms=NOW + 700)["issues"][fp]["state"], "FIXED")
        triage.observe(self.root, [ev(NOW + 800, 5, build=401)])                 # the fixed build: it came back
        l = triage.fold(self.root, now_ms=NOW + 900)
        self.assertEqual(l["issues"][fp]["state"], "RECURRING")
        hist = open(os.path.join(self.root, "ledger", "history.md")).read()
        self.assertIn("null check missing", hist); self.assertIn("pull/1", hist)

    def test_an_interrupted_investigation_returns_to_the_queue_and_then_to_the_owner(self):
        triage.observe(self.root, [ev(NOW, 1)]); fp = fp_of("breaker.read")
        triage.record(self.root, fp, "investigating", session="s1", now_ms=NOW + 1)
        self.assertEqual(triage.fold(self.root, now_ms=NOW + 3_600_000)["issues"][fp]["state"], "INVESTIGATING")
        self.assertEqual(triage.fold(self.root, now_ms=NOW + 9 * 3_600_000)["issues"][fp]["state"], "NEW")
        for k in (2, 3):
            triage.record(self.root, fp, "investigating", now_ms=NOW + k * 10 * 3_600_000)
        i = triage.fold(self.root, now_ms=NOW + 40 * 3_600_000)["issues"][fp]
        self.assertEqual((i["state"], i["abandoned"]), ("NEEDS_OWNER", 3))

    def test_failed_fixes_stop_after_two_attempts_and_events_are_idempotent(self):
        triage.observe(self.root, [ev(NOW, 1)]); fp = fp_of("breaker.read")
        self.assertIsNotNone(triage.record(self.root, fp, "fix-failed", "CI failed", now_ms=NOW + 1, key="k1"))
        self.assertIsNone(triage.record(self.root, fp, "fix-failed", "CI failed", now_ms=NOW + 2, key="k1"), "recorded once")
        self.assertEqual(triage.fold(self.root, now_ms=NOW + 3)["issues"][fp]["state"], "NEW")
        triage.record(self.root, fp, "fix-failed", "CI failed again", now_ms=NOW + 4, key="k2")
        self.assertEqual(triage.queue(triage.fold(self.root, now_ms=NOW + 5)), [])
        with self.assertRaises(ValueError):
            triage.record(self.root, fp, "fixed")

    def test_concurrent_writers_never_lose_each_others_updates(self):
        """The intake and two agent sessions write at the same time: different files, nothing overwritten."""
        triage.observe(self.root, [ev(NOW, 1), ev(NOW, 2, code="other")])
        a, b = fp_of("breaker.read"), fp_of("other")
        triage.record(self.root, a, "investigating", now_ms=NOW + 1)
        triage.observe(self.root, [ev(NOW + 2, 3)])                              # intake runs in between
        triage.record(self.root, b, "ignored", "expected while Wi-Fi is down", now_ms=NOW + 3)
        l = triage.fold(self.root, now_ms=NOW + 4)
        self.assertEqual((l["issues"][a]["state"], l["issues"][b]["state"], l["issues"][a]["count"]), ("INVESTIGATING", "IGNORED", 2))

    def test_notes_are_sanitized_before_they_become_permanent(self):
        triage.observe(self.root, [ev(NOW, 1)]); fp = fp_of("breaker.read")
        triage.record(self.root, fp, "fix-proposed", "cause: Bearer abc.def <script>x</script> " + "A" * 40, now_ms=NOW + 1)
        note = triage.fold(self.root, now_ms=NOW + 2)["issues"][fp]["rootCause"]
        self.assertNotIn("abc.def", note); self.assertNotIn("<", note); self.assertNotIn("A" * 40, note)

    def test_schedule_needs_positive_evidence_of_stability(self):
        day = lambda k: [dict(ev(NOW + k * DAY, k, code="hb", level="INFO"))]
        for k in range(3):
            triage.observe(self.root, day(k))
        self.assertEqual(triage.fold(self.root, now_ms=NOW + 2 * DAY)["schedule"]["every"], "6h")
        for k in range(3, 16):
            triage.observe(self.root, day(k))
        self.assertEqual(triage.fold(self.root, now_ms=NOW + 15 * DAY + 3600_000)["schedule"]["every"], "24h")
        s = triage.fold(self.root, now_ms=NOW + 18 * DAY)["schedule"]
        self.assertEqual(s["every"], "6h", "silence is not stability"); self.assertIn("missing", s["reason"])
        triage.observe(self.root, day(16) + day(17) + day(18) + [ev(NOW + 18 * DAY, 99, code="db", level="ERROR")])
        self.assertEqual(triage.fold(self.root, now_ms=NOW + 18 * DAY + 60_000)["schedule"]["every"], "6h", "instability resumes 6-hourly")
        triage.record(self.root, fp_of("db"), "fixed", build=402, now_ms=NOW + 18 * DAY + 120_000)
        self.assertEqual(triage.fold(self.root, now_ms=NOW + 18 * DAY + 180_000)["schedule"]["every"], "24h")
        triage.observe(self.root, [dict(ev(NOW + 18 * DAY + 200_000, 100), code="diagnostics-lost", fp="000000000000")])
        self.assertIn("lost", triage.fold(self.root, now_ms=NOW + 18 * DAY + 300_000)["schedule"]["reason"])


class GitConcurrencyTest(unittest.TestCase):
    """The intake and the agent push to the same private repository at the same time; both updates survive."""

    def test_agent_and_intake_pushes_do_not_lose_updates(self):
        from maint import agent_commit
        base = tempfile.mkdtemp()
        try:
            g = lambda *a, cwd=base: subprocess.run(["git", *a], cwd=cwd, check=True, capture_output=True)
            g("init", "-q", "--bare", "remote.git")
            g("clone", "-q", "remote.git", "seed")
            seed = os.path.join(base, "seed")
            triage.observe(seed, [ev(NOW, 1)])
            g("add", "-A", cwd=seed); g("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "seed", cwd=seed); g("push", "-q", "origin", "HEAD", cwd=seed)
            g("clone", "-q", "remote.git", "agent"); g("clone", "-q", "remote.git", "intake")
            agent, intk = os.path.join(base, "agent"), os.path.join(base, "intake")
            fp = fp_of("breaker.read")
            triage.record(agent, fp, "investigating", now_ms=NOW + 1); triage.fold(agent)          # agent also has a stale local fold
            triage.observe(intk, [ev(NOW + 2, 2)])                                                # intake adds a line meanwhile
            g("add", "-A", "ledger", cwd=intk); g("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "intake", cwd=intk); g("push", "-q", cwd=intk)
            self.assertEqual(agent_commit.commit(agent, "agent", sleep=lambda s: None), "pushed")
            g("clone", "-q", "remote.git", "check")
            l = triage.fold(os.path.join(base, "check"), now_ms=NOW + 3)
            self.assertEqual((l["issues"][fp]["count"], l["issues"][fp]["state"]), (2, "INVESTIGATING"))
        finally:
            shutil.rmtree(base)


class ReconcileTest(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp()
        triage.observe(self.root, [ev(NOW, 1), ev(NOW, 2, code="b"), ev(NOW, 3, code="c"), ev(NOW, 4, code="d")])
        self.fp = {c: fp_of(c) for c in ("breaker.read", "b", "c", "d")}
        for c in self.fp:
            triage.record(self.root, self.fp[c], "fix-proposed", "x", pr=f"https://pr/{c}", now_ms=NOW + 10)

    def tearDown(self):
        shutil.rmtree(self.root)

    def pr(self, code, n, state, **kw):
        return {"number": n, "url": f"https://pr/{n}", "headRefName": f"claude/maint-{self.fp[code]}", "state": state, **kw}

    def test_merged_released_closed_failed_ci_and_delayed_release_are_all_recorded_once(self):
        prs = [self.pr("breaker.read", 1, "MERGED", mergeCommit={"oid": "m1"}),
               self.pr("b", 2, "MERGED", mergeCommit={"oid": "m2"}),
               self.pr("c", 3, "CLOSED"),
               self.pr("d", 4, "OPEN", headRefOid="h4", statusCheckRollup=[{"status": "COMPLETED", "conclusion": "FAILURE"}, {"status": "COMPLETED", "conclusion": "SUCCESS"}])]
        rel = [{"tag": "v1.0.405", "build": 405, "commit": "r405"}]
        contains = lambda c, r: (c, r) == ("m1", "r405")
        rec, actions = reconcile.reconcile(self.root, prs, rel, contains, now_ms=NOW + 100)
        self.assertEqual(sorted(e[1] for e in rec), ["fix-failed", "fix-failed", "fixed"])
        self.assertTrue(any("waiting for a release" in a[1] for a in actions))
        rec2, _ = reconcile.reconcile(self.root, prs, rel, contains, now_ms=NOW + 200)
        self.assertEqual(rec2, [], "an interrupted session that runs again records nothing twice")
        l = triage.fold(self.root, now_ms=NOW + 300)
        self.assertEqual(l["issues"][self.fp["breaker.read"]]["fixedInBuild"], 405)
        self.assertEqual(l["issues"][self.fp["b"]]["state"], "FIX_PROPOSED")
        self.assertEqual(l["issues"][self.fp["c"]]["state"], "NEW")
        # The delayed release arrives later.
        rel.append({"tag": "v1.0.406", "build": 406, "commit": "r406"})
        reconcile.reconcile(self.root, prs, rel, lambda c, r: r == "r406" or (c, r) == ("m1", "r405"), now_ms=NOW + 400)
        self.assertEqual(triage.fold(self.root, now_ms=NOW + 500)["issues"][self.fp["b"]]["fixedInBuild"], 406)

    def test_stale_branches_and_missing_pull_requests_are_reported(self):
        prs = [self.pr("breaker.read", 1, "OPEN", headRefOid="h1", mergeStateStatus="BEHIND", statusCheckRollup=[{"status": "COMPLETED", "conclusion": "SUCCESS"}])]
        _, actions = reconcile.reconcile(self.root, prs, [], lambda *a: False, now_ms=NOW + 100)
        self.assertTrue(any("rebase" in a[1] for a in actions))
        rec, _ = reconcile.reconcile(self.root, prs, [], lambda *a: False, now_ms=NOW + 3 * DAY)
        self.assertEqual(len([e for e in rec if e[1] == "fix-failed"]), 3, "the three issues whose pull request is gone")


class GateTest(unittest.TestCase):
    """Audit item 1: the gate is fail-closed — only an explicit allowlist can be routine."""
    UI = "app/src/main/java/pk/nisar/solarmaster/ui/"

    def ev(self, files, added=()):
        files = [(f if len(f) == 4 else ("M", f[0], f[1], False)) for f in files]
        return gate.evaluate(None, None, files=files, added=list(added), rollback=None)

    def test_a_presentation_fix_with_a_test_is_routine(self):
        v = self.ev([(self.UI + "HistoryScreen.kt", 12), ("app/src/test/java/pk/nisar/solarmaster/HistoryTest.kt", 30)], ["val label = text.trim()"])
        self.assertTrue(v["routine"], v)

    def test_everything_outside_the_allowlist_needs_the_owner(self):
        for path in ["app/src/main/java/pk/nisar/solarmaster/core/BatteryLifetime.kt", "app/src/main/java/pk/nisar/solarmaster/core/EnergyPlanner.kt",
                     "app/src/main/java/pk/nisar/solarmaster/core/AdaptiveChargeRecovery.kt", "app/src/main/java/pk/nisar/solarmaster/data/BatteryRepository.kt",
                     "app/src/main/java/pk/nisar/solarmaster/data/NewUnknownThing.kt", "app/src/main/java/pk/nisar/solarmaster/service/Engine.kt",
                     "server/authority.js", "server/minute-history.js", "app/build.gradle.kts", "server/package.json", ".github/workflows/build.yml",
                     "tools/maintenance/maint/gate.py", "scripts/secret_scan.py", "app/src/main/AndroidManifest.xml", "app/schemas/x/18.json",
                     self.UI + "AutomationScreen.kt", self.UI + "SettingsScreen.kt", self.UI + "BatteryScreen.kt", self.UI + "LinkScreens.kt", "Makefile"]:
            v = self.ev([(path, 2), ("app/src/test/java/pk/nisar/solarmaster/T.kt", 5)])
            self.assertFalse(v["routine"], path)

    def test_wording_deletions_binaries_size_and_missing_tests_are_not_routine(self):
        t = ("app/src/test/java/X.kt", 2)
        self.assertFalse(self.ev([(self.UI + "Home.kt", 2), t], ["if (overVoltage) relayOff()"])["routine"])
        self.assertFalse(self.ev([(self.UI + "Home.kt", 2), t], ["val floatV = 13.5"])["routine"], "battery thresholds")
        self.assertFalse(self.ev([("D", self.UI + "Home.kt", 2, False), t])["routine"])
        self.assertFalse(self.ev([("M", "app/src/main/res/drawable/x.png", 0, True), t])["routine"])
        self.assertFalse(self.ev([(self.UI + "Home.kt", 2)])["routine"])
        self.assertFalse(self.ev([(self.UI + f"F{i}.kt", 30) for i in range(14)] + [t])["routine"])

    def test_a_rollback_needs_compatible_schemas(self):
        self.assertTrue(gate.evaluate(None, None, files=[], added=[], rollback="v1.0.300", schema_ok=True)["routine"])
        self.assertFalse(gate.evaluate(None, None, files=[], added=[], rollback="v1.0.300", schema_ok=False)["routine"])


class RollbackSchemaTest(unittest.TestCase):
    def test_an_older_release_cannot_open_an_upgraded_database(self):
        from maint import rollback_check
        heads = {"main": {"History": (18, "h18"), "Minute": (1, "m1")}, "v1": {"History": (17, "h17"), "Minute": (1, "m1")},
                 "v2": {"History": (18, "h18"), "Minute": (1, "m1")}, "v3": {"History": (18, "other")}}
        ok, problems = rollback_check.compatible("main", "v1", heads=lambda r: heads[r])
        self.assertFalse(ok); self.assertIn("schema 18 in use", problems[0])
        self.assertTrue(rollback_check.compatible("main", "v2", heads=lambda r: heads[r])[0])
        self.assertEqual(len(rollback_check.compatible("main", "v3", heads=lambda r: heads[r])[1]), 2)

    def test_the_schema_heads_of_this_repository_are_read(self):
        from maint import rollback_check
        h = rollback_check.schema_heads("HEAD")
        self.assertIn("pk.nisar.solarmaster.data.db.HistoryDatabase", h)
        self.assertTrue(rollback_check.compatible("HEAD", "HEAD")[0])


class ReleaseDecisionTest(unittest.TestCase):
    PR = {"number": 7, "headRefName": "claude/maint-0123456789ab", "headRefOid": "h1", "baseRefName": "main", "isCrossRepository": False}
    GREEN = [{"name": "build", "head_sha": "h1", "status": "completed", "conclusion": "success", "started_at": "2"},
             {"name": "android-device", "head_sha": "h1", "status": "completed", "conclusion": "success", "started_at": "2"}]
    ROUTINE = {"routine": True, "rollback": None, "reasons": []}

    def decide(self, **kw):
        from maint import release
        a = dict(pr=self.PR, check_runs=self.GREEN, contains_main=True, verdict=self.ROUTINE, last_release_age_s=2 * 86400, policy="true")
        a.update(kw)
        return release.decide(**a)

    def test_routine_green_and_current_is_merged(self):
        self.assertEqual(self.decide()[0], "merge")

    def test_policy_off_failed_or_missing_ci_and_stale_branch_publish_nothing(self):
        self.assertEqual(self.decide(policy="")[0], "skip")
        failed = [dict(self.GREEN[0]), dict(self.GREEN[1], conclusion="failure")]
        self.assertEqual(self.decide(check_runs=failed)[0], "wait")
        self.assertEqual(self.decide(check_runs=self.GREEN[:1])[0], "wait", "the device suite is mandatory")
        self.assertEqual(self.decide(check_runs=[dict(c, head_sha="old") for c in self.GREEN])[0], "wait", "CI of another commit does not count")
        rerun = self.GREEN + [dict(self.GREEN[1], conclusion="failure", started_at="3")]
        self.assertEqual(self.decide(check_runs=rerun)[0], "wait", "the newest run of each job counts")
        self.assertEqual(self.decide(contains_main=False)[0], "wait")
        self.assertEqual(self.decide(verdict={"routine": False, "rollback": None, "reasons": ["needs owner review"]})[0], "skip")
        self.assertEqual(self.decide(pr=dict(self.PR, isCrossRepository=True))[0], "skip")

    def test_the_daily_limit_delays_but_a_later_run_publishes_and_rollbacks_are_not_delayed(self):
        self.assertEqual(self.decide(last_release_age_s=3600)[0], "wait")
        self.assertEqual(self.decide(last_release_age_s=86400 + 1)[0], "merge", "reconsidered by the hourly run")
        self.assertEqual(self.decide(last_release_age_s=3600, verdict={"routine": True, "rollback": "v1.0.300", "reasons": []})[0], "merge")


class ReleaseInputsTest(unittest.TestCase):
    """Audit item 4: a changed DIAG_PUBLIC_KEY alone makes a new release necessary."""

    def test_build_settings_count_as_release_inputs(self):
        from maint import release_inputs as ri
        fp = ri.fingerprint(gate.ROOT, env={"DIAG_PUBLIC_KEY": "KEY-A"})
        self.assertEqual(fp, ri.fingerprint(gate.ROOT, env={"DIAG_PUBLIC_KEY": " KEY-A\n"}), "whitespace is not a change")
        notes = f"Solar Master 1.0.500\nsha256: {'a' * 64}\nbuild-inputs: {fp}\n"
        self.assertFalse(ri.needed(notes, fp), "nothing changed: no release")
        self.assertTrue(ri.needed(notes, ri.fingerprint(gate.ROOT, env={"DIAG_PUBLIC_KEY": "KEY-B"})), "only the diagnostics key changed")
        self.assertTrue(ri.needed(notes, ri.fingerprint(gate.ROOT, env={})), "the key was removed")
        self.assertTrue(ri.needed("Solar Master 1.0.37\nsha256: " + "b" * 64, fp), "a release from before this mechanism (v1.0.37)")
        self.assertNotEqual(fp, ri.fingerprint(gate.ROOT, env={"DIAG_PUBLIC_KEY": "KEY-A"}, rev="HEAD~1") if
                            subprocess.run(["git", "-C", gate.ROOT, "diff", "--quiet", "HEAD~1", "HEAD", "--", *ri.PATHS]).returncode else "x")


class WorkflowPolicyTest(unittest.TestCase):
    """Signing isolation, mandatory CI and who may act: the release machinery's own configuration."""
    WF = os.path.join(gate.ROOT, ".github", "workflows")

    def load(self, name):
        import yaml
        with open(os.path.join(self.WF, name)) as f:
            return yaml.safe_load(f)

    def setUp(self):
        try:
            import yaml  # noqa: F401
        except ImportError:
            if os.environ.get("CI"):
                raise
            self.skipTest("PyYAML not installed")

    def test_only_the_sign_job_sees_the_signing_key_after_all_mandatory_jobs(self):
        b = self.load("build.yml")
        for name in os.listdir(self.WF):
            text = open(os.path.join(self.WF, name)).read()
            if name != "build.yml":
                self.assertNotIn("secrets.KEY", text, name)
        jobs = b["jobs"]
        for j in ("build", "android-device"):
            self.assertNotIn("secrets.", json.dumps(jobs[j]), j)
        sign = jobs["sign"]
        self.assertEqual(sorted(sign["needs"]), ["android-device", "build", "e2e-gate"])
        self.assertEqual(sign["environment"], "release")
        self.assertNotIn("claude", sign["if"]); self.assertIn("refs/heads/main", sign["if"])
        self.assertFalse(any("actions/checkout" in str(st.get("uses")) for st in sign["steps"]), "the signing job runs no repository code")
        steps = {st.get("name"): st for st in sign["steps"]}
        self.assertIn("needs.build.outputs.unsigned_sha", steps["The file is the tested one"]["run"])
        self.assertIn("109b8931480ae4f957462ffb9ad4fb77f2b947415c4d1d2d2b3f3d0540471261", steps["Signing and package evidence"]["run"])
        self.assertFalse(any("action-gh-release" in str(st.get("uses")) for st in sign["steps"]), "signing does not publish")
        self.assertEqual(sign["permissions"]["contents"], "read")
        verify = jobs["release-verify"]
        self.assertIn("sign", verify["needs"]); self.assertNotIn("secrets.", json.dumps(verify))
        vtext = json.dumps(verify)
        self.assertIn("another certificate", vtext); self.assertIn("version code not higher", vtext); self.assertIn("application-debuggable", vtext)
        check = [st for st in verify["steps"] if st.get("name") == "Write the emulator check"][0]["run"]
        self.assertNotIn("&& start", check, "a failed install must never just skip its launch check")
        for phase in ("previous-release", "update", "fresh-install"):
            self.assertIn(f"RELEASE_VERIFY {phase} install=FAILED\"; FAIL=1", check)
        pub = jobs["publish"]
        self.assertEqual(sorted(pub["needs"]), ["build", "release-verify", "sign"])
        self.assertIn("refs/heads/main", pub["if"]); self.assertIn("release_needed == 'true'", pub["if"])
        rel = [st for st in pub["steps"] if "action-gh-release" in str(st.get("uses"))][0]
        self.assertIn("build-inputs: ${{ needs.build.outputs.build_inputs }}", rel["with"]["body"])
        need = [st for st in jobs["build"]["steps"] if st.get("name") == "Release needed?"][0]
        self.assertIn("maint.release_inputs", need["run"])
        self.assertEqual(b["permissions"], {"contents": "read"})
        self.assertIn("refs/heads/main", jobs["android-device"]["if"]); self.assertIn("claude/maint-", jobs["android-device"]["if"])

    def test_the_intake_keeps_its_secrets_from_the_agent_and_one_expiring_store(self):
        with open(os.path.join(os.path.dirname(__file__), "..", "private-repo", ".github", "workflows", "intake.yml")) as f:
            import yaml
            w = yaml.safe_load(f)
        steps = w["jobs"]["intake"]["steps"]
        text = json.dumps(steps)
        ledger = [st for st in steps if st.get("with", {}).get("repository") == "nisar87/solar-master-ledger"][0]
        self.assertEqual(ledger["with"]["token"], "${{ secrets.LEDGER_PUSH_TOKEN }}", "the ledger lives in a repository without secrets")
        tool = [st for st in steps if st.get("with", {}).get("repository") == "nisar87/Inverter_Management"][0]
        self.assertEqual(tool["with"]["ref"], "${{ vars.INTAKE_TOOLS_COMMIT }}")
        verify = [st for st in steps if (st.get("name") or "").startswith("Verify the reviewed code")][0]["run"]
        self.assertIn("INTAKE_TOOLS_TREE", verify); self.assertIn("--require-hashes", verify)
        order = [st.get("name") or st.get("uses", "") for st in steps]
        self.assertLess(order.index("Verify the reviewed code and install pinned dependencies"), order.index("Fetch, verify and file new batches"),
                        "the secrets reach only verified code")
        up = [st for st in steps if "upload-artifact" in str(st.get("uses"))][0]
        self.assertLessEqual(up["with"]["retention-days"], 31)
        prune = order.index("Keep only the newest store (older copies would outlive the 30-day retention)")
        self.assertGreater(prune, order.index(up["uses"])); self.assertIn("-X DELETE", text)
        self.assertNotIn("git add -A diagnostics", text, "raw lines never enter Git")

    def test_release_and_rollback_never_write_main_directly(self):
        r = self.load("maintenance-release.yml")
        self.assertIn("schedule", r[True] if True in r else r["on"], "delayed fixes are reconsidered")
        text = open(os.path.join(self.WF, "maintenance-rollback.yml")).read()
        self.assertNotIn("HEAD:main", text); self.assertIn("gh pr create", text); self.assertIn("rollback_check", text)
        self.assertIn("github.repository_owner", text)
        g = self.load("maintenance-gate.yml")["jobs"]["gate"]["steps"][0]
        self.assertEqual(g["with"]["ref"], "${{ github.base_ref }}")


if __name__ == "__main__":
    unittest.main()
