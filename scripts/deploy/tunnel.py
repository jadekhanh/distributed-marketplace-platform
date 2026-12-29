#!/usr/bin/env python3
"""
Owner side: reach a tunnel run's application through AWS Systems Manager port forwarding. Nothing is opened on the
instance's security group.

  tunnel.py --profile P --account-id N --run-id R [--local-port 8443] --apply

Fetches the run's CA certificate over Run Command (not over the connection it authenticates), saves it beside the run
record, then keeps `https://127.0.0.1:<local port>` forwarded to the instance's loopback port 443 until interrupted.
Run it again after a dropped session: nothing on the instance changes. Needs the Session Manager plugin.
The tunnel is closed when this program ends, however it ends short of SIGKILL, and no later than the run's manual
teardown time (minute 95). The plugin listens on localhost only.
Without --apply nothing is called.
"""
import argparse, datetime, json, os, pathlib, shutil, signal, socket, subprocess, sys, time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import certificate, infra
from cloud import Cloud, run_record, verify_account
from common import DeployError, write_private
from parameters import REGION

DOCUMENT = "AWS-StartPortForwardingSession"  # forwards to the instance itself, never to another host
REMOTE_PORT = 443
CA_ON_HOST = "/etc/marketplace/tls/ca.pem"


def fetch_ca(cloud, instance_id, sleep=time.sleep):
    pem = certificate.run_on_host(cloud, instance_id, "cat " + CA_ON_HOST, sleep).strip() + "\n"
    if not pem.startswith("-----BEGIN CERTIFICATE-----\n") or pem.count("-----BEGIN ") != 1:
        raise DeployError("the host did not return exactly one certificate: has deploy.py run?")
    return pem


def session_command(profile, instance_id, local_port):
    return ["aws", "ssm", "start-session", "--profile", profile, "--region", REGION, "--target", instance_id,
            "--document-name", DOCUMENT, "--parameters",
            json.dumps({"portNumber": [str(REMOTE_PORT)], "localPortNumber": [str(local_port)]})]


def seconds_left(record, now=None):
    """Until the run's manual teardown: a tunnel is never left behind for longer than the demonstration."""
    end = (record.get("deadlines") or {}).get("startTeardown")
    left = 0 if not end else (datetime.datetime.fromisoformat(end)
                              - (now or datetime.datetime.now(datetime.timezone.utc))).total_seconds()
    if left <= 0:
        raise DeployError("this run is at or past its teardown time")
    return left


def require_free(port):
    """Something already listening there would receive what was meant for the tunnel."""
    with socket.socket() as s:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            s.bind(("127.0.0.1", port))
        except OSError:
            raise DeployError("local port %d is already in use (an earlier tunnel?)" % port) from None


def forward(command, seconds, popen=subprocess.Popen, killpg=os.killpg):
    """Run the session in its own process group, so that the CLI and the plugin it starts are stopped together.
    Returns the exit status, or None when the time was up."""
    def stop(number, frame):
        raise KeyboardInterrupt

    previous = {n: signal.signal(n, stop) for n in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP)}
    child = None
    try:
        child = popen(command, stdin=subprocess.DEVNULL, start_new_session=True)
        return child.wait(timeout=seconds)
    except subprocess.TimeoutExpired:
        return None
    finally:
        for n in previous:  # a second Ctrl-C must not interrupt the clean-up
            signal.signal(n, signal.SIG_IGN)
        if child is not None:
            # SIGINT first: the plugin then ends the session at AWS too. The group may outlive its first process.
            for how in (signal.SIGINT, signal.SIGKILL):
                try:
                    killpg(child.pid, how)
                except (ProcessLookupError, PermissionError):
                    break
                try:
                    child.wait(timeout=10)
                    time.sleep(1)
                except subprocess.TimeoutExpired:
                    pass
        for n, handler in previous.items():
            signal.signal(n, handler)


def prepare(cloud, run_id, record, sleep=time.sleep):
    """(instance id, CA certificate) of a running tunnel run whose group has no inbound rule."""
    if record.get("access") != "tunnel":
        raise DeployError("this run was not started with --access tunnel")
    instance, group_id = certificate.live_instance(cloud, run_id, record)
    group, _ = certificate.group_and_owner(cloud, run_id, group_id, "tunnel")
    problems = infra.ingress_problems(group["IpPermissions"], None)
    if problems:
        raise DeployError("a tunnel run must have no inbound rule: " + "; ".join(problems))
    return instance["InstanceId"], fetch_ca(cloud, instance["InstanceId"], sleep)


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--profile")
    p.add_argument("--account-id")
    p.add_argument("--region", default=REGION)
    p.add_argument("--run-id")
    p.add_argument("--local-port", type=int, default=8443)
    p.add_argument("--state-dir", default="~/.marketplace-runs")
    p.add_argument("--apply", action="store_true")
    a = p.parse_args(argv)
    if not a.apply:
        print("would fetch the run's CA certificate and forward 127.0.0.1:%d to the instance's port %d through Systems "
              "Manager. Nothing was called." % (a.local_port, REMOTE_PORT))
        return
    try:
        if not a.run_id or not infra.RUN_ID.match(a.run_id):
            raise DeployError("--run-id is required")
        if not 1024 <= a.local_port <= 65535:
            raise DeployError("--local-port must be between 1024 and 65535")
        if not shutil.which("session-manager-plugin"):
            raise DeployError("the Session Manager plugin is not installed")
        require_free(a.local_port)
        cloud = Cloud(a.profile)
        verify_account(cloud, a.account_id or "", a.region)
        # the lock is let go before the session starts: deploy.py and teardown.py need it while the tunnel is open
        with run_record(a.state_dir, a.run_id) as (record, _):
            seconds = seconds_left(record)
            instance_id, pem = prepare(cloud, a.run_id, record)
        cafile = pathlib.Path(a.state_dir).expanduser() / (a.run_id + "-ca.pem")
        write_private(str(cafile), pem, 0o600)
        print("CA certificate: %s\nUse: demo.py ... --ip 127.0.0.1 --port %d --cafile %s\n"
              "Do not add this CA to the keychain. Ctrl-C closes the tunnel." % (cafile, a.local_port, cafile),
              flush=True)
        status = forward(session_command(a.profile, instance_id, a.local_port), seconds)
        print("tunnel closed: the run's teardown time was reached" if status is None else "tunnel closed")
        if status:
            sys.exit("the session ended with status %d: run this command again to reconnect" % status)
    except DeployError as e:
        sys.exit("FAILED: %s" % e)
    except KeyboardInterrupt:
        print("tunnel closed")


if __name__ == "__main__":
    main()
