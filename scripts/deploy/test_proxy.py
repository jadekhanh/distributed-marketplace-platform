#!/usr/bin/env python3
"""
The real proxy service of docker-compose.proxy.yml in front of small stand-in upstreams, with a certificate from a
throwaway private CA. Needs Docker and openssl. No AWS, no certificate authority on the internet, synthetic values.
Starts its own Compose projects and removes only those. Also runs deploy/stack.py against stand-in containers.
"""
import concurrent.futures, http.client, json, os, pathlib, re, ssl, subprocess, sys, tempfile, time, unittest
from unittest import mock

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(HERE))
import tls
from common import DeployError

PROJECT = "proxytest%d" % os.getpid()
PYTHON = "python:3.13-alpine@sha256:2dafa4c95926379dcc636436837cce19e084c7c42cf65f141e011529febca06e"
PORTS = {"auth": 8083, "catalog": 8084, "cart": 8085, "order": 8080, "seller": 8086, "review": 8088,
         "notification": 8087, "inventory": 8081, "payment": 8082}
PUBLIC = ("auth", "catalog", "cart", "order", "seller", "review", "notification")
# answers with what reached it
STUB = """
import http.server, json, os, time
class H(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        print("HIT", self.path, "SLEEP" if b"SLEEP" in body else "", flush=True)
        if b"SLEEP" in body:
            time.sleep(8)
        answer = json.dumps({"service": os.environ["NAME"], "method": self.command, "path": self.path,
                             "headers": {k.lower(): v for k, v in self.headers.items()}, "length": len(body)}).encode()
        self.send_response(200)
        for k, v in (("Content-Type", "application/json"), ("Content-Length", str(len(answer))),
                     ("X-Frame-Options", "SAMEORIGIN"), ("Cache-Control", "public")):
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(answer)
    do_GET = do_POST
    def log_message(self, *a):
        pass
http.server.ThreadingHTTPServer(("", int(os.environ["PORT"])), H).serve_forever()
"""
state = {}


def compose(*args, check=True):
    done = subprocess.run(["docker", "compose", "-p", PROJECT, "--project-directory", str(ROOT),
                           "-f", str(ROOT / "docker-compose.proxy.yml"), "-f", state["override"], *args],
                          env=state["env"], capture_output=True, text=True, timeout=240)
    if check and done.returncode:
        raise RuntimeError("compose %s: %s" % (args[0], done.stderr[-1500:]))
    return done.stdout + (done.stderr if args[0] == "logs" else "")


def published(port):
    return int(compose("port", "proxy", str(port)).strip().rsplit(":", 1)[1])


def certificate():
    state["ca"] = tls.private_ca("127.0.0.1", state["tls"], None)
    os.chmod(state["tls"], 0o755)  # synthetic key: the proxy's user must read it on any host
    for f in state["tls"].iterdir():
        os.chmod(f, 0o644)


def setUpModule():
    tmp = tempfile.TemporaryDirectory(dir=os.environ.get("RUNNER_TEMP"))
    unittest.addModuleCleanup(tmp.cleanup)
    base = pathlib.Path(tmp.name).resolve()
    os.chmod(base, 0o755)
    state["tls"], state["acme"] = base / "tls", base / "acme"
    (state["acme"] / ".well-known/acme-challenge").mkdir(parents=True)
    (state["acme"] / ".well-known/acme-challenge/token-1").write_text("challenge-answer")
    (base / "secret").write_text("outside-the-webroot")
    os.symlink(base / "secret", state["acme"] / ".well-known/acme-challenge/link")
    for p in state["acme"].rglob("*"):
        if not p.is_symlink():
            os.chmod(p, 0o755 if p.is_dir() else 0o644)
    os.chmod(state["acme"], 0o755)
    certificate()
    services = {"%s-service" % n: {"image": PYTHON, "command": ["python", "-c", STUB.replace("$", "$$")],
                                   "environment": {"NAME": n, "PORT": str(p)}, "mem_limit": "64m"}
                for n, p in PORTS.items()}
    state["override"] = str(base / "stubs.json")
    pathlib.Path(state["override"]).write_text(json.dumps({"services": services}))
    state["env"] = dict(os.environ, MARKETPLACE_TLS_DIR=str(state["tls"]), MARKETPLACE_ACME_DIR=str(state["acme"]),
                        PROXY_BIND="127.0.0.1", PROXY_HTTPS_PORT="0", PROXY_HTTP_PORT="0", PROXY_READ_TIMEOUT="3s")
    unittest.addModuleCleanup(compose, "down", "-v", "--remove-orphans", "-t", "1", check=False)
    compose("up", "-d", "--wait", "--wait-timeout", "120")
    state["https"], state["http"] = published(8443), published(8080)
    tls.verify("127.0.0.1", str(state["tls"] / "ca.pem"), ("127.0.0.1", state["https"]))
    for _ in range(30):  # the stubs have no health check
        if all(call("POST", "/%s/graphql" % n, "{}")[0] == 200 for n in PUBLIC):
            return
        time.sleep(1)
    raise RuntimeError("stubs did not come up")


def call(method, path, body=None, headers=None, plain=False):
    if plain:
        connection = http.client.HTTPConnection("127.0.0.1", state["http"], timeout=20)
    else:
        context = ssl.create_default_context(cadata=state["ca"])
        connection = http.client.HTTPSConnection("127.0.0.1", state["https"], timeout=20, context=context)
    try:
        try:
            connection.request(method, path, body=body,
                               headers=dict({"Content-Type": "application/json"}, **(headers or {})))
        except (BrokenPipeError, ConnectionResetError):
            pass  # refused before the whole body was sent; the answer is still there to read
        answer = connection.getresponse()
        data = answer.read()
        return answer.status, {k.lower(): v for k, v in answer.getheaders()}, data
    finally:
        connection.close()


def upstream(path, body="{}", headers=None):
    status, _, data = call("POST", path, body, headers)
    assert status == 200, (path, status)
    return json.loads(data)


class A_Routing(unittest.TestCase):
    def test_each_public_route_reaches_its_service_with_the_path_written_by_the_proxy(self):
        for name in PUBLIC:
            seen = upstream("/%s/graphql" % name)
            self.assertEqual((name, "/graphql", "POST"), (seen["service"], seen["path"], seen["method"]))
        seen = upstream("/catalog/graphql?secret=1&x=/internal")
        self.assertEqual("/graphql", seen["path"])

    def test_everything_else_is_not_found(self):
        for path in ("/", "/graphql", "/graphiql", "/auth/graphiql", "/auth/graphql/", "/auth/graphql/x",
                     "/AUTH/graphql", "/inventory/graphql", "/payment/graphql", "/internal/users/1",
                     "/auth/internal/users/1", "/order/internal/orders/by-seller/1", "/actuator/health",
                     "/auth/actuator/health", "/catalog/actuator/info", "/order/health", "/healthz",
                     "/auth/graphql/../internal/users/1", "/auth/%2e%2e/internal/users/1",
                     "/catalog/products/abc/images", "/catalog/products/1/images/2", "/catalog/internal/products/1",
                     "/catalog/graphql/schema", "/.well-known/acme-challenge/token-1"):
            for method in ("GET", "POST"):
                self.assertEqual(404, call(method, path)[0], (method, path))

    def test_only_post(self):
        for method in ("GET", "PUT", "DELETE", "PATCH", "OPTIONS", "HEAD"):
            for path in ("/auth/graphql", "/order/graphql", "/catalog/products/7/images"):
                self.assertEqual(405, call(method, path)[0], (method, path))

    def test_the_token_is_forwarded_and_trusted_headers_from_outside_are_not(self):
        seen = upstream("/order/graphql", headers={
            "Authorization": "Bearer synthetic.jwt.value", "X-Service-Authorization": "forged",
            "X-Forwarded-For": "10.0.0.1", "X-Forwarded-Host": "evil.example", "Forwarded": "for=10.0.0.1",
            "X-Real-IP": "10.0.0.1", "Cookie": "session=x", "X-Forwarded-Proto": "http",
            "X_Service_Authorization": "forged"})["headers"]
        self.assertEqual("Bearer synthetic.jwt.value", seen["authorization"])
        self.assertEqual("https", seen["x-forwarded-proto"])
        self.assertNotIn("10.0.0.1", seen["x-forwarded-for"])
        self.assertEqual({"host", "authorization", "content-type", "x-forwarded-for", "x-forwarded-proto",
                          "content-length"}, set(seen))
        self.assertEqual("order-service:8080", seen["host"])

    def test_own_origin_is_removed_and_a_foreign_one_is_passed_on(self):
        host = "127.0.0.1:%d" % state["https"]
        self.assertNotIn("origin", upstream("/order/graphql", headers={"Origin": "https://" + host})["headers"])
        for origin in ("https://evil.example", "http://" + host):
            self.assertEqual(origin, upstream("/order/graphql", headers={"Origin": origin})["headers"]["origin"])

    def test_security_headers_replace_the_services(self):
        for status_path in ("/auth/graphql", "/nothing"):
            headers = call("POST", status_path, "{}")[1]
            self.assertEqual(("DENY", "no-store", "nosniff", "nginx"),
                             (headers["x-frame-options"], headers["cache-control"],
                              headers["x-content-type-options"], headers["server"]))
            self.assertNotIn("access-control-allow-origin", headers)


class B_Bodies(unittest.TestCase):
    def test_graphql_limits(self):
        self.assertEqual(200, call("POST", "/auth/graphql", "a" * 3000)[0])
        self.assertEqual(413, call("POST", "/auth/graphql", "a" * 5000)[0])
        self.assertEqual(200, call("POST", "/order/graphql", "a" * 60000)[0])
        self.assertEqual(413, call("POST", "/order/graphql", "a" * 70000)[0])

    def test_a_full_size_image_fits_with_its_multipart_wrapping(self):
        def upload(size):
            body = (b"--B\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.png\"\r\n"
                    b"Content-Type: image/png\r\n\r\n" + os.urandom(size) + b"\r\n--B--\r\n")
            return call("POST", "/catalog/products/42/images", body,
                        {"Content-Type": "multipart/form-data; boundary=B", "Authorization": "Bearer t"}), len(body)

        (status, _, data), sent = upload(5 * 1024 * 1024)
        seen = json.loads(data)
        self.assertEqual((200, "/products/42/images", sent), (status, seen["path"], seen["length"]))
        self.assertTrue(seen["headers"]["content-type"].startswith("multipart/form-data; boundary="))
        self.assertEqual(413, upload(6 * 1024 * 1024 + 1)[0][0])


class C_Certificates(unittest.TestCase):
    def test_verification_is_real(self):
        port, ca = ("127.0.0.1", state["https"]), str(state["tls"] / "ca.pem")
        tls.verify("127.0.0.1", ca, port, attempts=1)
        with self.assertRaises(DeployError):  # not publicly trusted
            tls.verify("127.0.0.1", None, port, attempts=1)
        with self.assertRaises(DeployError):  # right CA, wrong address
            tls.verify("127.0.0.2", ca, port, attempts=1)
        with tempfile.TemporaryDirectory() as tmp:
            tls.private_ca("127.0.0.1", pathlib.Path(tmp), None)
            with self.assertRaises(DeployError):  # someone else's CA
                tls.verify("127.0.0.1", str(pathlib.Path(tmp) / "ca.pem"), port, attempts=1)

    def test_http_serves_challenges_and_nothing_else(self):
        self.assertEqual((200, b"challenge-answer"),
                         call("GET", "/.well-known/acme-challenge/token-1", plain=True)[::2])
        for path in ("/", "/auth/graphql", "/.well-known/acme-challenge/missing", "/.well-known/",
                     "/.well-known/acme-challenge/../../../secret", "/.well-known/acme-challenge/link"):
            status, headers, data = call("GET", path, plain=True)
            self.assertIn(status, (400, 403, 404), path)
            self.assertNotIn(b"outside-the-webroot", data)
            self.assertNotIn("location", headers)
        self.assertEqual(404, call("POST", "/auth/graphql", "{}", plain=True)[0])
        self.assertEqual(405, call("POST", "/.well-known/acme-challenge/token-1", "x", plain=True)[0])

    def test_a_new_certificate_is_picked_up_by_a_reload(self):
        old = state["ca"]
        certificate()
        compose("kill", "-s", "HUP", "proxy")
        tls.verify("127.0.0.1", str(state["tls"] / "ca.pem"), ("127.0.0.1", state["https"]))
        self.assertNotEqual(old, state["ca"])


class D_Failures(unittest.TestCase):
    def test_a_slow_upstream_times_out_and_is_not_asked_twice(self):
        started = time.monotonic()
        self.assertEqual(504, call("POST", "/cart/graphql", "SLEEP")[0])
        self.assertLess(time.monotonic() - started, 7)
        time.sleep(1)
        self.assertEqual(1, len(re.findall(r"HIT /graphql SLEEP", compose("logs", "--no-color", "cart-service"))))

    def test_a_missing_service_is_a_502_and_its_replacement_is_found_at_a_new_address(self):
        def address():
            return subprocess.run(["docker", "inspect", "--format",
                                   "{{range $k,$v := .NetworkSettings.Networks}}{{$k}}={{$v.IPAddress}} {{end}}",
                                   compose("ps", "-q", "review-service").strip()],
                                  capture_output=True, text=True, check=True).stdout

        before = address()
        compose("rm", "-sf", "review-service")
        self.assertIn(call("POST", "/review/graphql", "{}")[0], (502, 504))
        self.assertEqual(200, call("POST", "/auth/graphql", "{}")[0])
        fillers = []
        try:  # occupy the freed addresses, so that the new container cannot get the old one
            for network in ("edge", "default"):
                name = "%s-filler-%s" % (PROJECT, network)
                subprocess.run(["docker", "run", "-d", "--name", name, "--network", "%s_%s" % (PROJECT, network),
                                PYTHON, "sleep", "300"], check=True, capture_output=True)
                fillers.append(name)
            compose("up", "-d", "review-service")
            self.assertNotEqual(before, address())
            deadline = time.monotonic() + 20
            while call("POST", "/review/graphql", "{}")[0] != 200:
                self.assertLess(time.monotonic(), deadline, "the new container was not found")
                time.sleep(1)
        finally:
            for name in fillers:
                subprocess.run(["docker", "rm", "-f", name], capture_output=True)

    def test_the_proxy_is_confined(self):
        for target in ("inventory-service:8081", "payment-service:8082"):
            self.assertIn("refused", compose("exec", "-T", "proxy", "sh", "-c",
                                             "wget -q -T 2 -O- http://%s/ 2>&1 || echo refused" % target))
        out = compose("exec", "-T", "proxy", "sh", "-c", "id -u; touch /etc/nginx/x 2>&1 || true; "
                      "grep -E 'CapEff|NoNewPrivs' /proc/self/status; env")
        self.assertEqual("101", out.split()[0])
        self.assertIn("Read-only", out)
        self.assertRegex(out, r"CapEff:\s+0000000000000000")
        self.assertRegex(out, r"NoNewPrivs:\s+1")
        self.assertNotRegex(out, r"(?i)password|jwt|internal_auth|aws_")


class E_Limits(unittest.TestCase):
    def test_0_normal_validation_traffic_is_never_limited(self):
        time.sleep(1)
        statuses = [call("POST", "/%s/graphql" % n, "{}")[0] for _ in range(8) for n in PUBLIC if n != "auth"]
        statuses += [call("POST", "/auth/graphql", "{}")[0] for _ in range(6)]
        self.assertEqual({200}, set(statuses), len(statuses))

    def flood(self, path, count, workers):
        with concurrent.futures.ThreadPoolExecutor(workers) as pool:
            return list(pool.map(lambda _: call("POST", path, "{}")[0], range(count)))

    def test_1_login_upload_and_graphql_floods_get_429_and_recover(self):
        for path, count, workers, wait in (("/auth/graphql", 30, 4, 2.5), ("/catalog/products/1/images", 10, 2, 6.5),
                                           ("/order/graphql", 200, 16, 1.5)):
            statuses = self.flood(path, count, workers)
            self.assertIn(429, statuses, path)
            self.assertIn(200, statuses, path)
            self.assertLessEqual(set(statuses), {200, 429}, path)
            time.sleep(wait)
            self.assertEqual(200, call("POST", path, "{}")[0], path + " did not recover")


class F_Logs(unittest.TestCase):
    def test_nothing_sensitive_is_logged(self):
        marks = ["SECRET-%s" % m for m in ("query", "path", "jwt", "body", "cookie", "referer", "agent", "http", "dead")]
        headers = {"Authorization": "Bearer SECRET-jwt", "Cookie": "SECRET-cookie", "Referer": "SECRET-referer",
                   "User-Agent": "SECRET-agent"}
        time.sleep(2)
        call("POST", "/auth/graphql?X-Amz-Signature=SECRET-query", '{"password":"SECRET-body"}', headers)
        call("GET", "/reset/SECRET-path?t=SECRET-query", headers=headers)
        call("GET", "/x?X-Amz-Signature=SECRET-http", plain=True)
        call("POST", "/order/graphql", "SECRET-body" * 7000, headers)          # 413
        call("POST", "/order/graphql", "SECRET-body" * 3000, headers)          # buffered to a file
        compose("stop", "-t", "1", "notification-service")
        call("POST", "/notification/graphql?q=SECRET-dead", "{}", headers)     # upstream error
        compose("start", "notification-service")
        time.sleep(1)
        logs = compose("logs", "--no-color", "proxy")
        self.assertRegex(logs, r"POST auth \d{3} ")
        self.assertRegex(logs, r"POST notification 50[24] ")
        for mark in marks + ["X-Amz", "Bearer"]:
            self.assertNotIn(mark, logs)


class G_Stack(unittest.TestCase):
    """deploy/stack.py against real Docker: group start-up, health waiting, image reporting and diagnostics, with
    stand-in containers under the production service names."""
    def test_groups_start_in_order_and_only_health_counts(self):
        import stack as stacks
        project = PROJECT + "stack"
        health = {"test": ["CMD", "test", "-f", "/tmp/up"], "interval": "1s", "retries": 30}
        run = "sleep 2; echo password=synthetic-secret-value; touch /tmp/up; sleep 600"
        services = {name: {"image": PYTHON, "command": ["sh", "-c", run], "healthcheck": health, "mem_limit": "32m",
                           "stop_signal": "SIGKILL"} for name in stacks.LONG_RUNNING}
        services["kafka-init"] = {"image": PYTHON, "command": ["true"]}
        with tempfile.TemporaryDirectory() as tmp:
            model = pathlib.Path(tmp, "stack.json")
            model.write_text(json.dumps({"services": services}))
            environment = pathlib.Path(tmp, "env")
            environment.write_text("")
            stack = stacks.Stack(tmp, [model], [environment], say=lambda text: None)
            with mock.patch.object(stacks, "PROJECT", project):
                try:
                    stack.start({})
                    found = stack.containers()
                    self.assertEqual(set(stacks.LONG_RUNNING) | {"kafka-init"}, set(found))
                    self.assertEqual(("running", "healthy", PYTHON), tuple(
                        found["order-service"][k] for k in ("status", "health", "image")))
                    self.assertEqual(("exited", 0), (found["kafka-init"]["status"], found["kafka-init"]["exit"]))
                    stack.start({})  # repeating it is harmless, the one-shot included
                    stack.require_stable(2)
                    stack.compose("exec", "-T", "cart-service", "rm", "/tmp/up")
                    services_down = ("cart-service",)
                    stack.run(["docker", "compose", "-p", project, "--project-directory", tmp, "-f", str(model),
                               "stop", "-t", "0", *services_down])
                    with self.assertRaisesRegex(DeployError, "not healthy in time: cart-service"):
                        stack.wait(services_down, 3)
                    text = stack.diagnostics()
                    self.assertIn("cart-service: exited", text)
                    self.assertIn("password=", text)
                    self.assertNotIn("synthetic-secret-value", text)
                finally:
                    stack.compose("down", "-v", "-t", "0", check=False)


if __name__ == "__main__":
    unittest.main()
