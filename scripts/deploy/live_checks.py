#!/usr/bin/env python3
"""
Owner side: the checks of a live demonstration. Each is bounded and may be repeated. Without --apply a command that
would call AWS or the application says what it would do and stops.

  live_checks.py snapshot  --profile P --file F --apply          record the bucket's objects (before the launch)
  live_checks.py preserved --profile P --file F --apply          every one of them is still there, unchanged
  live_checks.py host      --profile P --account-id N --run-id R [--rotate] --apply
  live_checks.py listener  [--local-port 8443]                   the tunnel listens on loopback only
  live_checks.py images    --cafile C --demo-state S [--local-port 8443] [--token-file T] --apply
                           the demo image is readable with its presigned URL and refused without it. With --token-file,
                           a second run after --rotate also shows the application signing with new credentials.
  live_checks.py overwrite --profile marketplace-secrets --account-id N --run-id R --apply --authorized-write
                           WRITES a disposable parameter, expects overwriting it to be denied, then deletes it.
                           Only when the owner has authorised it.

Never prints a credential, token, password, object key or presigned URL.
"""
import argparse, hashlib, json, os, pathlib, subprocess, sys, urllib.error, urllib.parse, urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import certificate, demo, infra, stack as stacks
from cloud import Cloud, run_record, verify_account
from common import DeployError, access_mode, write_private
from parameters import PREFIX, REGION

BUCKET = "jade-and-plushies-gang-marketplace"
DEMO_PREFIX = "deployment/products/"  # the demonstration writes, and teardown deletes, only here
HOST_SCRIPT = "/opt/marketplace/scripts/deploy/host_checks.py"


def objects(cloud):
    """key -> [ETag, size] of everything outside the demonstration's prefix. The CLI follows the pages itself."""
    listed = cloud("s3api", "list-objects-v2", "--bucket", BUCKET).get("Contents") or []
    return {o["Key"]: [o["ETag"], o["Size"]] for o in listed if not o["Key"].startswith(DEMO_PREFIX)}


def snapshot(cloud, path):
    if os.path.exists(path):
        raise DeployError("a snapshot is already there: it is never replaced")
    found = objects(cloud)
    write_private(path, json.dumps(found), 0o600)
    return "recorded %d objects" % len(found)


def preserved(cloud, path):
    before, now = json.loads(pathlib.Path(path).read_text()), objects(cloud)
    gone = sum(key not in now for key in before)
    changed = sum(key in now and now[key] != value for key, value in before.items())
    if gone or changed:
        raise DeployError("of %d recorded objects, %d are gone and %d changed" % (len(before), gone, changed))
    return "all %d recorded objects are unchanged" % len(before)


def on_host(cloud, run_id, record, rotate, sleep=None):
    access_mode(record.get("access"))
    instance, _ = certificate.live_instance(cloud, run_id, record)
    command = 'PATH="$PATH:/snap/bin" python3 ' + HOST_SCRIPT + (" --rotate" if rotate else "")
    kwargs = {} if sleep is None else {"sleep": sleep}
    try:
        return certificate.run_on_host(cloud, instance["InstanceId"], command, limit=240, wait=270, **kwargs)
    except DeployError as e:
        raise DeployError("host checks failed\n" + (getattr(e, "output", "") or str(e))[-4000:]) from None


def loopback_only(lsof_output):
    """Every listener named in `lsof -nP -iTCP:<port> -sTCP:LISTEN` output is a loopback address."""
    names = [line.split()[-2] for line in lsof_output.splitlines() if line.endswith("(LISTEN)")]
    if not names:
        raise DeployError("nothing is listening: is the tunnel open?")
    if not all(n.rsplit(":", 1)[0] in ("127.0.0.1", "[::1]") for n in names):
        raise DeployError("something listens beyond loopback on that port")
    return "listening on loopback only"


def status_of(url):
    """The HTTP status of a GET, TLS verified; neither the URL nor the answer goes anywhere."""
    try:
        with urllib.request.urlopen(url, timeout=20) as answer:
            return answer.status
    except urllib.error.HTTPError as e:
        return e.code
    except (urllib.error.URLError, OSError) as e:
        raise DeployError("the object store could not be reached (%s)" % type(e).__name__) from None


def images(ask, state, token_file=None, fetch=demo.fetch_url, status=status_of):
    client = demo.Demo(ask, fetch)
    product = client.gql("catalog", "query($id:ID!){product(id:$id){images{url}}}", {"id": state["product"]})
    signed = [i["url"] for i in product["product"]["images"] if "X-Amz-Signature" in i["url"]]
    demo.require(len(signed) == 1, "the product has %d presigned image URLs, not one" % len(signed))
    parts = urllib.parse.urlsplit(signed[0])
    demo.require(parts.scheme == "https" and parts.hostname.endswith(".amazonaws.com") and BUCKET in parts.netloc
                 + parts.path and ("/" + DEMO_PREFIX) in urllib.parse.unquote(parts.path),
                 "the image is not an S3 object under the demonstration's prefix")
    demo.require(fetch(signed[0]) == demo.PNG, "the image read back differs from the one uploaded")
    refused = status(urllib.parse.urlunsplit(parts._replace(query="")))
    demo.require(refused == 403, "without authorisation the object answered HTTP %d, not 403" % refused)
    told = "presigned retrieval works; without it the object is refused"
    if token_file:
        token = urllib.parse.parse_qs(parts.query).get("X-Amz-Security-Token", [""])[0]
        demo.require(bool(token), "the URL was not signed with temporary credentials")
        digest, path = hashlib.sha256(token.encode()).hexdigest(), pathlib.Path(token_file)
        if path.exists():
            demo.require(path.read_text() != digest, "the application still signs with the earlier credentials")
            path.unlink()
            return told + "; it now signs with renewed credentials"
        write_private(str(path), digest, 0o600)
        told += "; signing credentials noted (run --rotate, then this again)"
    return told


def overwrite(cloud, run_id):
    """Expects the NeverOverwrite deny. The fixture is created, never an existing parameter, and always removed."""
    name = "%s/disposable-check/%s" % (PREFIX, run_id)
    body = {"Name": name, "Type": "String", "Value": "disposable, not a secret"}
    cloud("ssm", "put-parameter", body=dict(body, Overwrite=False))
    try:
        try:
            cloud("ssm", "put-parameter", body=dict(body, Value="overwritten", Overwrite=True))
        except DeployError as e:
            if "AccessDenied" not in str(e):
                raise
            return "overwriting a parameter is denied"
        raise DeployError("overwriting a parameter was ALLOWED")
    finally:
        cloud("ssm", "delete-parameter", "--name", name)


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("check", choices=("snapshot", "preserved", "host", "listener", "images", "overwrite"))
    p.add_argument("--profile")
    p.add_argument("--account-id")
    p.add_argument("--run-id")
    p.add_argument("--file")
    p.add_argument("--cafile")
    p.add_argument("--demo-state")
    p.add_argument("--token-file")
    p.add_argument("--local-port", type=int, default=8443)
    p.add_argument("--rotate", action="store_true")
    p.add_argument("--authorized-write", action="store_true")
    p.add_argument("--state-dir", default="~/.marketplace-runs")
    p.add_argument("--apply", action="store_true")
    a = p.parse_args(argv)
    try:
        if a.check == "listener":
            done = subprocess.run(["lsof", "-nP", "-iTCP:%d" % a.local_port, "-sTCP:LISTEN"],
                                  capture_output=True, text=True, timeout=30)
            return print("PASS " + loopback_only(done.stdout))
        if not a.apply:
            return print("would run the %s check. Nothing was called." % a.check)
        if a.check == "images":
            if not (a.cafile and a.demo_state):
                raise DeployError("--cafile and --demo-state are required")
            state = json.loads(pathlib.Path(a.demo_state).read_text())
            ask = lambda path, body, headers: stacks.call("127.0.0.1", path, body, headers, cafile=a.cafile,
                                                          port=a.local_port)
            return print("PASS " + images(ask, state, a.token_file))
        cloud = Cloud(a.profile)
        if a.check in ("snapshot", "preserved"):
            if not a.file:
                raise DeployError("--file is required")
            return print("PASS " + (snapshot if a.check == "snapshot" else preserved)(cloud, a.file))
        if not a.run_id or not infra.RUN_ID.match(a.run_id):
            raise DeployError("--run-id is required")
        if a.check == "overwrite" and not a.authorized_write:
            raise DeployError("this check writes to Parameter Store: add --authorized-write once the owner has agreed")
        verify_account(cloud, a.account_id or "", REGION)
        if a.check == "overwrite":
            return print("PASS " + overwrite(cloud, a.run_id))
        with run_record(a.state_dir, a.run_id) as (record, _):
            print(on_host(cloud, a.run_id, record, a.rotate))
    except (DeployError, OSError, KeyError, ValueError, subprocess.TimeoutExpired) as e:
        sys.exit("FAIL: %s" % (e if isinstance(e, DeployError) else type(e).__name__))


if __name__ == "__main__":
    main()
