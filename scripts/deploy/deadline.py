#!/usr/bin/env python3
"""
Host side, as root, run every minute by marketplace-deadline.timer. Powers the instance off (it is launched to
terminate on shutdown) 110 minutes after launch, or after 45 minutes if the deployment never reported healthy.
The launch time is read once from instance metadata and kept on disk, so a reboot cannot postpone anything.
Whatever cannot be established counts as expired. <state>/healthy is written by scripts/deploy/host.py after a verified
first deployment and counts only if it names this launch.
"""
import datetime, json, pathlib, subprocess, sys, time, urllib.request

STATE = pathlib.Path("/var/lib/marketplace")
HEALTHY_BY = datetime.timedelta(minutes=45)
SHUTDOWN_AT = datetime.timedelta(minutes=110)
METADATA = "http://169.254.169.254/latest"


def parse(text):
    moment = datetime.datetime.fromisoformat(text.replace("Z", "+00:00"))
    if moment.tzinfo is None:
        raise ValueError("time without a zone")
    return moment


def metadata_launch_time():
    token = urllib.request.urlopen(urllib.request.Request(
        METADATA + "/api/token", method="PUT", headers={"X-aws-ec2-metadata-token-ttl-seconds": "60"}),
        timeout=5).read().decode()
    document = urllib.request.urlopen(urllib.request.Request(
        METADATA + "/dynamic/instance-identity/document", headers={"X-aws-ec2-metadata-token": token}), timeout=5)
    return json.load(document)["pendingTime"]


def launch_time(state, fetch, sleep=time.sleep):
    record = state / "deadline.json"
    if not record.exists():
        for attempt in range(5):
            try:
                launched = parse(fetch())
                break
            except Exception:
                if attempt == 4:
                    raise
                sleep(3)
        state.mkdir(parents=True, exist_ok=True)
        with open(record, "x") as f:  # never rewritten
            json.dump({"launched": launched.isoformat(), "shutdown": (launched + SHUTDOWN_AT).isoformat()}, f)
    return parse(json.loads(record.read_text())["launched"])


def reason_to_stop(now, launched, healthy):
    if now >= launched + SHUTDOWN_AT:
        return "the 110 minute deadline has passed"
    if now >= launched + HEALTHY_BY and not healthy:
        return "not healthy 45 minutes after launch"
    return None


def healthy(state, launched):
    """The marker of this launch and no other; anything unreadable is no marker."""
    try:
        return parse(json.loads((state / "healthy").read_text())["launched"]) == launched
    except Exception:
        return False


def power_off():
    subprocess.run(["systemctl", "poweroff"], check=True)


def check(state=STATE, fetch=metadata_launch_time, now=None, stop=power_off, sleep=time.sleep):
    try:
        launched = launch_time(state, fetch, sleep)
        reason = reason_to_stop(now or datetime.datetime.now(datetime.timezone.utc), launched,
                                healthy(state, launched))
    except Exception as e:
        reason = "the deadline cannot be established (%s)" % type(e).__name__
    if reason:
        print("powering off: " + reason, flush=True)
        stop()
    return reason


if __name__ == "__main__":
    check()
    sys.exit(0)
