"""Run against disposable Wrangler D1 and R2 bindings over local HTTPS."""
from concurrent.futures import ThreadPoolExecutor
import http.client
import io
import json
import os
from pathlib import Path
import runpy
import secrets
import signal
import socket
import ssl
import struct
import subprocess
import tempfile
import time
import unittest
import zipfile
import zlib

HERE = Path(__file__).resolve().parent
TOOL = HERE.parents[1] / "tools/feedback"
FORM = {"app": "Example", "text": "测试", "contact": ""}
GROUP = {"version": "1.2.3", "system": "Windows 11", "failure": "station.one"}


def record(files=b"", **fields):
    head = json.dumps(FORM | fields, ensure_ascii=False).encode()
    return len(head).to_bytes(2, "big") + head + files


def image():
    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(bytes(4))) + chunk(b"IEND", b""))


def archive(entries, attr=0, level=None):
    # Stream descriptors and zero attributes match Go's archive/zip output.
    class Stream(io.BytesIO):
        def seek(self, *args):
            raise io.UnsupportedOperation()
    output = Stream()
    with zipfile.ZipFile(output, "w", zipfile.ZIP_DEFLATED) as z:
        for name, data in entries.items():
            method = zipfile.ZIP_STORED if name.endswith(".png") else zipfile.ZIP_DEFLATED
            z.writestr(name, data, compress_type=method, compresslevel=level)
            z.getinfo(name).external_attr = attr
    return output.getvalue()


class Worker(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        cls.root = root = Path(temp.name)
        cls.env = dict(os.environ, HOME=str(root), WRANGLER_SEND_METRICS="false",
                       SSL_CERT_FILE=str(root / "tls.pem"))
        cls.key = secrets.token_hex(32)
        admin = root / ".config/overlap/feedback/admin.key"
        admin.parent.mkdir(parents=True)
        admin.write_text(cls.key)
        admin.chmod(0o600)
        (root / "test.env").write_text(f"ADMIN_KEY={cls.key}\nQUOTA_KEY={secrets.token_hex(32)}\n")
        subprocess.run(["openssl", "req", "-x509", "-nodes", "-newkey", "rsa:2048", "-days", "1",
                        "-keyout", "tls.key", "-out", "tls.pem", "-subj", "/CN=localhost",
                        "-addext", "subjectAltName=IP:127.0.0.1"], check=True, cwd=root,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        cls.context = ssl.create_default_context(cafile=root / "tls.pem")
        cls.sql("--file", "schema.sql")
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            cls.port = s.getsockname()[1]
        process = subprocess.Popen([
            "wrangler", "dev", "--local", "--ip", "127.0.0.1", "--port", str(cls.port),
            "--local-protocol", "https", "--https-cert-path", root / "tls.pem",
            "--https-key-path", root / "tls.key", "--persist-to", root / "state",
            "--test-scheduled", "--no-infer-origin-from-routes", "--log-level", "error",
            "--env-file", root / "test.env"
        ], cwd=HERE, env=cls.env, start_new_session=True, stdin=subprocess.DEVNULL)
        def stop():
            if process.poll() is None:
                os.killpg(process.pid, signal.SIGTERM)
                process.wait(timeout=10)
        cls.addClassCleanup(stop)
        deadline = time.monotonic() + 25
        while process.poll() is None and time.monotonic() < deadline:
            try:
                if cls.call("GET", "/health")[0] == 204:
                    return
            except OSError:
                pass
            time.sleep(.1)
        raise RuntimeError("local Worker did not start")

    @classmethod
    def sql(cls, *args):
        result = subprocess.check_output(["wrangler", "d1", "execute", "DB", "--local",
                                          "--persist-to", cls.root / "state", "--json", *args],
                                         cwd=HERE, env=cls.env)
        return json.loads(result)[-1]["results"]

    @classmethod
    def call(cls, method, path, body=None, **headers):
        conn = http.client.HTTPSConnection("127.0.0.1", cls.port, context=cls.context, timeout=15)
        try:
            conn.request(method, path, body, headers)
            response = conn.getresponse()
            if response.getheader("Access-Control-Allow-Origin") is not None:
                raise AssertionError("unexpected CORS")
            return response.status, response.read()
        finally:
            conn.close()

    def post(self, data, draft=None, **headers):
        return self.call("POST", "/v1/feedback", data, **({
            "X-Draft-ID": draft or secrets.token_hex(16),
            "Content-Type": "application/vnd.feedback.v1"
        } | headers))

    def cli(self, *args, ok=True):
        result = subprocess.run([TOOL, "--local-port", str(self.port), *args],
                                capture_output=True, text=True, env=self.env)
        self.assertFalse(self.key in result.stdout + result.stderr)
        self.assertEqual(result.returncode == 0, ok, result.stderr)
        return result.stdout

    def setUp(self):
        self.sql("--command", "DELETE FROM quota; DELETE FROM reports")

    def test_private_roundtrip(self):
        files = {"summary.json": b'{"version":"1.2.3"}', "pc/log.txt": b"fixture",
                 "说明.txt": "测试", "screenshots/1.png": image()}
        data = record(archive(files), **GROUP, text="x" * 1999 + "🔵", contact="连" * 200)
        draft = secrets.token_hex(16)
        status, body = self.post(data, draft)
        self.assertEqual(status, 200)
        self.assertRegex(body, rb'^\{"number":"[2-9A-HJ-NP-Z]{7}"\}$')
        number = json.loads(body)["number"]
        self.assertEqual(self.post(record(), draft), (200, body))
        path = "/admin/" + number
        for verb, target in [("GET", "/admin"), ("GET", path), ("DELETE", path), ("POST", path+"/done")]:
            self.assertEqual(self.call(verb, target, Authorization="Bearer " + "0"*64), (404, b""))
        listing = self.cli("list", "--new")
        self.assertIn("Example / 1.2.3 / station.one / Windows 11", listing)
        self.assertIn("NEW   " + number, listing)
        folder = self.root / "received"
        self.cli("get", number, folder)
        self.cli("get", number, folder, ok=False)
        fields = json.loads((folder / "feedback.json").read_text())
        self.assertEqual(fields["contact"], "连" * 200)
        for name, content in files.items():
            self.assertEqual((folder / fields["files"][name]).read_bytes(),
                             content.encode() if isinstance(content, str) else content)
        self.cli("done", number)
        self.assertNotIn(number, self.cli("list", "--new"))
        self.assertIn("done  " + number, self.cli("list"))
        self.cli("delete", number)
        self.cli("get", number, self.root / "absent", ok=False)
        self.assertNotIn(number, self.cli("list"))
        self.assertEqual(self.post(record(archive({"screenshots/1.png": image()})))[0], 200)

    def test_large_archive(self):
        files = {"summary.json": b"{}"}
        for i in range(10):
            files[f"numbers/measure-170000000000{i}.txt"] = b"F 1\n" * 524200
        data = archive(files, level=0)
        self.assertTrue((20 << 20) - 4096 < len(data) <= 20 << 20)
        report = record(data, **GROUP)
        status, body = self.post(report)
        self.assertEqual(status, 200)
        path = "/admin/" + json.loads(body)["number"]
        self.assertEqual(self.call("GET", path, Authorization="Bearer " + self.key), (200, report))

    def test_pages(self):
        self.sql("--command", """
            WITH RECURSIVE seq(n) AS (VALUES(0) UNION ALL SELECT n+1 FROM seq WHERE n<200)
            INSERT INTO reports(number, draft, object, created, status, app, bytes)
            SELECT 'ABCD'||char(50+n/64, 50+(n/8)%8, 50+n%8), n, n, unixepoch(), 'new', 'Example', 64
            FROM seq
        """)
        self.assertIn("201 new", self.cli("list"))

    def test_concurrent_retry_and_recovery(self):
        draft = secrets.token_hex(16)
        data = record(text="original")
        with ThreadPoolExecutor(3) as pool:
            results = list(pool.map(lambda _: self.post(data, draft), range(3)))
        self.assertEqual(len(set(results)), 1)
        self.assertEqual(results[0][0], 200)
        number = json.loads(results[0][1])["number"]
        self.assertEqual(self.cli("list").count(number), 1)
        # Model an interruption just after R2 committed, before D1 published the row.
        self.sql("--command", "UPDATE reports SET status='pending',app=NULL")
        self.assertNotIn(number, self.cli("list"))
        self.assertEqual(self.post(record(text="replaced"), draft), results[0])
        self.assertEqual(self.call("GET", "/admin/" + number, Authorization="Bearer " + self.key), (200, data))
        self.assertNotEqual(self.post(record(app="Second"), draft)[1], results[0][1])

    def test_limits(self):
        data = record()
        status, body = self.post(data, "a" * 32)
        self.assertEqual(status, 200)
        self.sql("--command", "UPDATE quota SET n=16")
        with ThreadPoolExecutor(3) as pool:
            results = list(pool.map(lambda _: self.post(data)[0], range(7)))
        self.assertEqual(sorted(results), [200]*4 + [429]*3)
        self.assertEqual(self.post(data, "a" * 32), (200, body))
        quota = self.sql("--command", "SELECT length(bucket) AS len, n FROM quota ORDER BY len")
        self.assertEqual(quota, [{"len": 0, "n": 20}, {"len": 64, "n": 20}])
        self.sql("--command", "DELETE FROM quota WHERE bucket != ''; UPDATE quota SET n=399")
        with ThreadPoolExecutor(2) as pool:
            self.assertEqual(sorted(pool.map(lambda _: self.post(data)[0], range(2))), [200, 429])
        self.sql("--command", "UPDATE quota SET n=1,bytes=1073741820 WHERE bucket=''")
        self.assertEqual(self.post(data), (429, b""))

    def test_ipv6_quota(self):
        def status(address):
            return self.post(record(), **{"CF-Connecting-IP": address})[0]

        self.assertEqual(status("2001:db8::1:0:0:2"), 200)
        self.sql("--command", "UPDATE quota SET n=20 WHERE bucket != ''")
        self.assertEqual(status("2001:0DB8:0:0:abcd::1"), 429)
        self.assertEqual(status("2001:db8:0:1::1"), 200)
        self.assertEqual(status("192.0.2.10"), 200)
        self.assertEqual(status("192.0.2.11"), 200)
        groups = self.sql("--command", "SELECT count(*) AS n FROM quota WHERE bucket != ''")
        self.assertEqual(groups, [{"n": 4}])

    def test_expiry(self):
        number = json.loads(self.post(record())[1])["number"]
        self.sql("--command", "UPDATE quota SET day=day-1; UPDATE reports SET created=created-7776001")
        self.assertNotIn(number, self.cli("list"))
        self.cli("get", number, self.root / "expired", ok=False)
        self.assertEqual(self.call("GET", "/__scheduled")[0], 200)
        self.assertEqual(self.sql("--command", "SELECT * FROM reports"), [])
        self.assertEqual(self.sql("--command", "SELECT * FROM quota"), [])

    def test_rejections(self):
        for method in ("GET", "OPTIONS", "PUT"):
            self.assertEqual(self.call(method, "/v1/feedback"), (404, b""))
        self.assertEqual(self.post(record(), Origin="https://example.org"), (404, b""))
        self.assertEqual(self.post(record(), **{"Content-Type": "text/plain"}), (400, b""))
        for data in (record(text="  "), record(text="🚩" * 2001), record(contact="x"*201),
                     record(app="../bad"), record(unexpected="value"), record(b"not a ZIP"),
                     record(b"PK\x03\x04"), record(**GROUP), b"\x00\x02\xff\xff"):
            self.assertEqual(self.post(data), (400, b""))
        self.assertEqual(self.post(record(bytes((20 << 20)+1))), (413, b""))
        self.assertEqual(self.sql("--command", "SELECT * FROM quota"), [])

    def test_unsafe_archives(self):
        save = runpy.run_path(str(TOOL))["save"]
        folder = self.root / "bad"
        summary = {"summary.json": b"{}"}
        for bad in (archive(summary | {"../escape": b"x"}),
                    archive(summary | {"pc/log.txt": b"link"}, 0o120777 << 16),
                    archive(summary | {"pc/log.txt": bytes(4 << 20)}),
                    archive(summary | {"screenshots/4.png": image()}),
                    archive(summary | {"screenshots/1.png": b"not an image"}),
                    archive(summary | {"C:\\x": b"x"})):
            data = record(bad, **GROUP)
            self.assertEqual(self.post(data), (400, b""))
            with self.assertRaises(ValueError):
                save(data, folder)
            self.assertFalse(folder.exists())
        broken = archive({"screenshots/1.png": image().replace(b"IDAT", b"FAIL")})
        with self.assertRaises(ValueError):
            save(record(broken), folder)
        self.assertFalse(folder.exists())


if __name__ == "__main__":
    unittest.main(verbosity=2)
