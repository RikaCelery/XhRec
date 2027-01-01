#!/usr/bin/env python3
"""Exercise the rolling release script without GitHub credentials or network access."""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).with_name("publish-dev-build.sh").resolve()
FILES = ("XhRec-all.jar", "XhCut-all.jar", "extension.tar", "SHA256SUMS")
SHA = "new-commit"

# Simulate GitHub's asset API, including an error after --clobber removes the
# old asset and a response lost after a successful upload.
FAKE_GH = r'''#!/usr/bin/env python3
import hashlib, json, os, re, sys
from pathlib import Path
p = Path(os.environ["MOCK_STATE"])
s = json.loads(p.read_text())
args = sys.argv[1:]
def save():
    p.write_text(json.dumps(s))
def fail():
    save()
    sys.exit(1)
if args[0] == "api":
    path = next(a for a in args[1:] if a.startswith("repos/"))
    if path.endswith("/git/ref/heads/main"):
        print(s["main"])
    elif path.endswith("/releases"):
        print("123")
    elif path.endswith("/git/matching-refs/tags/dev-build"):
        print("refs/tags/dev-build")
    elif path.endswith("/commits/dev-build"):
        print("old-commit")
    elif "/compare/" in path:
        print("- test commit")
    elif "/releases/123/assets?" in path:
        if s.get("read_error"):
            fail()
        name = re.search(r'\.name == "([^"]+)"', args[-1])[1]
        if name in s["assets"]:
            data = bytes.fromhex(s["assets"][name])
            digest = "" if s.get("without_digest") else "sha256:" + hashlib.sha256(data).hexdigest()
            print(f"uploaded\t{len(data)}\t{digest}")
    elif path.endswith("/git/refs/tags/dev-build"):
        s["tag_updated"] = True
        save()
    else:
        fail()
elif args[:2] == ["release", "view"]:
    print("Handwritten notes\n<!-- release-notes: kept by hand above, regenerated below -->")
elif args[:2] == ["release", "upload"]:
    name = args[3]
    s["uploads"].append(name)
    s["assets"].pop(name, None)
    mode = s.get("mode")
    if name == "XhRec-all.jar" and (mode == "permanent" or (mode == "transient" and s["uploads"].count(name) == 1)):
        fail()
    s["assets"][name] = Path(name).read_bytes().hex()
    if name == "XhRec-all.jar" and mode == "lost_response":
        fail()
    save()
elif args[:2] == ["release", "download"]:
    sys.stdout.buffer.write(bytes.fromhex(s["assets"][args[args.index("--pattern") + 1]]))
elif args[:2] == ["release", "edit"]:
    s["notes_updated"] = True
    save()
else:
    fail()
'''


class PublishDevBuildTest(unittest.TestCase):
    def run_publish(self, **options):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            assets = root / "build" / "ci-artifacts"
            assets.mkdir(parents=True)
            for name in FILES[:-1]:
                (assets / name).write_bytes(("new:" + name).encode())
            (assets / FILES[-1]).write_text("".join(
                f"{hashlib.sha256((assets / name).read_bytes()).hexdigest()}  {name}\n"
                for name in FILES[:-1]
            ))
            expected = {name: (assets / name).read_bytes().hex() for name in FILES}
            state = dict(
                main=SHA, uploads=[], assets={name: b"old".hex() for name in FILES},
                tag_updated=False, notes_updated=False,
            )
            state.update(options)
            if state.pop("already_correct", False):
                state["assets"] = expected.copy()
            state_path = root / "state.json"
            state_path.write_text(json.dumps(state))
            bindir = root / "bin"
            bindir.mkdir()
            for name, script in (("gh", FAKE_GH), ("sleep", "#!/bin/sh\nexit 0\n")):
                executable = bindir / name
                executable.write_text(script)
                executable.chmod(0o755)
            env = dict(
                os.environ, PATH=f"{bindir}:{os.environ['PATH']}", MOCK_STATE=str(state_path),
                GH_REPO="test/test", GITHUB_SHA=SHA, GITHUB_SERVER_URL="https://example.invalid", GITHUB_RUN_ID="1",
            )
            env.pop("GH_TOKEN", None)
            env.pop("GITHUB_TOKEN", None)
            result = subprocess.run(["bash", str(SCRIPT)], cwd=root, env=env, capture_output=True, text=True)
            return result, json.loads(state_path.read_text()), expected

    def assert_published(self, result, state, expected):
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(state["assets"], expected)
        self.assertTrue(state["tag_updated"])
        self.assertTrue(state["notes_updated"])

    def test_deleted_asset_retried(self):
        result, state, expected = self.run_publish(mode="transient")
        self.assert_published(result, state, expected)
        self.assertEqual(state["uploads"], [FILES[0], *FILES])

    def test_lost_upload_response_not_clobbered_again(self):
        result, state, expected = self.run_publish(mode="lost_response")
        self.assert_published(result, state, expected)
        self.assertEqual(state["uploads"], list(FILES))

    def test_correct_assets_are_reused(self):
        result, state, expected = self.run_publish(already_correct=True, without_digest=True)
        self.assert_published(result, state, expected)
        self.assertEqual(state["uploads"], [])

    def test_persistent_failure_does_not_move_tag_or_replace_remaining_assets(self):
        result, state, _ = self.run_publish(mode="permanent")
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(state["tag_updated"])
        self.assertFalse(state["notes_updated"])
        self.assertEqual(state["uploads"], [FILES[0]] * 3)

    def test_asset_list_failure_does_not_delete_assets(self):
        result, state, _ = self.run_publish(read_error=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(state["uploads"], [])
        self.assertFalse(state["tag_updated"])

    def test_stale_commit_never_publishes(self):
        result, state, _ = self.run_publish(main="newer-commit")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(state["uploads"], [])
        self.assertFalse(state["tag_updated"])


if __name__ == "__main__":
    unittest.main()
