import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("migrate-v1-to-v2.py")
spec = importlib.util.spec_from_file_location("migrate", SCRIPT)
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)


class MigrationTest(unittest.TestCase):
    def make_v1(self, root: Path):
        (root / "list.conf").write_text(
            "#https://xhamsterlive.com/alice q:720p limit:120 size:500M pkey:abc nopublic nofreespy autopay:private maxticket:80 maxgroup:20\n"
            "https://stripchat.com/bob q:480p autopay\n"
            "; https://stripchat.com/ignored q:240p\n"
            "https://chaturbate.com/carol q:highest\n"
            "https://unknown.example/nope q:720p\n",
            encoding="utf-8",
        )
        (root / "users.txt").write_text("# comment\nfoo=bar; sessionid=SECRET_1\n; ignored\nSECOND_COOKIE\n", encoding="utf-8")
        (root / "xhrec.json").write_text(json.dumps({
            "platformHosts": ["stripchat.com"], "thumbHost": "img.example",
            "streamAuthKey": "k", "decryptKeys": {"k": "v"},
            "maskSensitiveLogs": False, "logLevel": "debug", "apiToken": "SECRET_API_TOKEN_XYZ",
        }), encoding="utf-8")

    def test_outputs_are_conservative_and_private(self):
        with tempfile.TemporaryDirectory() as td:
            base = Path(td)
            v1 = base / "v1"; v1.mkdir(); self.make_v1(v1)
            out = base / "out"
            self.assertEqual(m.main(["--v1-dir", str(v1), "--out", str(out)]), 0)
            plan = json.loads((out / "migration-plan.json").read_text())
            rooms = plan["rooms"]
            self.assertEqual(len(rooms), 3)
            alice, bob, carol = rooms
            self.assertEqual((alice["platform"], alice["name"], alice["armed"]), ("xhamsterlive", "alice", False))
            self.assertEqual(alice["quality"], "720p")
            self.assertEqual(alice["timeLimitSeconds"], 120)
            self.assertEqual(alice["sizeLimitBytes"], 500_000_000)
            self.assertEqual(alice["sourceOptions"], {"pkey": "abc"})
            self.assertEqual(alice["accessPolicy"], {
                "recordPublic": False, "recordFreeSpy": False, "autoPayTicket": False,
                "autoPayGroup": False, "autoPaySpy": True, "maxTicketRate": 80, "maxGroupRate": 20,
            })
            self.assertEqual((bob["armed"], bob["quality"]), (True, "480p"))
            self.assertEqual((bob["accessPolicy"]["autoPayTicket"], bob["accessPolicy"]["autoPaySpy"]), (True, True))
            self.assertEqual((bob["accessPolicy"]["autoPayGroup"], bob["accessPolicy"]["recordPublic"]), (False, True))
            self.assertEqual((carol["platform"], carol["accessPolicy"]), ("chaturbate", {"recordPublic": True}))
            self.assertEqual(plan["settings"], {"logLevel": "DEBUG", "mask": False})
            xh = json.loads((out / "xhamsterlive.json").read_text())
            self.assertEqual(xh["accounts"][0]["cookie"], "foo=bar; sessionid=SECRET_1")
            self.assertEqual(xh["accounts"][1]["cookie"], "SECOND_COOKIE")
            self.assertEqual((xh["platformHosts"], xh["thumbHost"], xh["streamAuthKey"]), (["stripchat.com"], "img.example", "k"))
            self.assertEqual((out / "v2.env").read_text().strip(), "XHREC_API_TOKEN=SECRET_API_TOKEN_XYZ")
            for name in ("xhamsterlive.json", "v2.env", "migration-plan.json"):
                self.assertEqual((out / name).stat().st_mode & 0o777, 0o600)
            self.assertIn("unknown.example", (out / "MIGRATION-README.txt").read_text())
            self.assertFalse((out / "rooms.json").exists())

    def test_refuses_overwrite_without_force_and_never_modifies_v1(self):
        with tempfile.TemporaryDirectory() as td:
            base = Path(td); v1 = base / "v1"; v1.mkdir(); self.make_v1(v1)
            before = (v1 / "list.conf").read_text()
            out = base / "out"
            self.assertEqual(m.main(["--v1-dir", str(v1), "--out", str(out)]), 0)
            with self.assertRaises(SystemExit):
                m.main(["--v1-dir", str(v1), "--out", str(out)])
            self.assertEqual(m.main(["--v1-dir", str(v1), "--out", str(out), "--force"]), 0)
            self.assertEqual((v1 / "list.conf").read_text(), before)
            self.assertFalse((out / "rooms.json").exists())

    def test_size_parser_matches_v2_examples(self):
        self.assertEqual(m.parse_size("0"), 0)
        self.assertEqual(m.parse_size("500M"), 500_000_000)
        self.assertEqual(m.parse_size("2G"), 2_000_000_000)
        self.assertEqual(m.parse_size("100Ki"), 102_400)
        self.assertEqual(m.parse_size("1G200M"), 1_200_000_000)

    def test_apply_uses_v2_api_and_never_puts_token_in_output(self):
        import http.server
        import threading
        import urllib.parse
        calls = []
        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass
            def reply(self, text):
                body = text.encode()
                self.send_response(200); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
            def do_GET(self):
                u = urllib.parse.urlparse(self.path); q = urllib.parse.parse_qs(u.query)
                calls.append((u.path, q))
                if u.path == "/api/v2/add":
                    self.reply(str(sum(1 for p, _ in calls if p == "/api/v2/add")))
                elif u.path == "/mask/status":
                    self.reply("true")
                elif u.path == "/mask/toggle":
                    self.reply("false")
                else:
                    self.reply("OK")
            def do_POST(self):
                n = int(self.headers.get("Content-Length", "0")); body = self.rfile.read(n).decode()
                u = urllib.parse.urlparse(self.path)
                q = urllib.parse.parse_qs(u.query); q.update(urllib.parse.parse_qs(body))
                calls.append((u.path, q))
                self.reply("DEBUG")
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True); thread.start()
        try:
            with tempfile.TemporaryDirectory() as td:
                base = Path(td); v1 = base / "v1"; v1.mkdir(); self.make_v1(v1)
                out = base / "out"
                rc = m.main(["--v1-dir", str(v1), "--out", str(out), "--apply", "--insecure", "--token", "REQUEST_TOKEN_XYZ", "--server", f"http://127.0.0.1:{server.server_port}"])
                self.assertEqual(rc, 0)
                adds = [q for path, q in calls if path == "/api/v2/add"]
                self.assertEqual(len(adds), 3)
                self.assertTrue(all(q.get("token") == ["REQUEST_TOKEN_XYZ"] for _, q in calls))
                alice = adds[0]
                self.assertEqual((alice["name"], alice["platform"], alice["active"], alice["quality"]), (["alice"], ["xhamsterlive"], ["false"], ["720p"]))
                self.assertEqual((alice["limit"], alice["size"], alice["autoPaySpy"], alice["maxTicketRate"]), (["120"], ["500000000"], ["true"], ["80"]))
                filters = [(q["id"][0], q["kind"][0], q["v"][0]) for path, q in calls if path == "/api/v2/filter"]
                self.assertEqual(filters, [("1", "public", "false"), ("1", "freespy", "false")])
                self.assertTrue(any(path == "/log/level" and q.get("level") == ["DEBUG"] for path, q in calls))
                self.assertEqual(sum(1 for path, _ in calls if path == "/mask/toggle"), 1)
                self.assertNotIn("REQUEST_TOKEN_XYZ", (out / "MIGRATION-README.txt").read_text())
                self.assertNotIn("SECRET_API_TOKEN_XYZ", (out / "MIGRATION-README.txt").read_text())
        finally:
            server.shutdown(); server.server_close()


if __name__ == "__main__":
    unittest.main()
