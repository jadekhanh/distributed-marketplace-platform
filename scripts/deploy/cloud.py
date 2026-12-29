"""One AWS session: an explicit profile, one region, a verified account, and the local record of a run."""
import contextlib, fcntl, json, os, pathlib, sys, tempfile

from common import DeployError, aws, write_private
from parameters import REGION


class Cloud:
    def __init__(self, profile):
        if not profile or profile == "default":
            raise DeployError("name a profile with --profile; the default profile is never used")
        if any(os.environ.get(k) for k in ("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "AWS_SESSION_TOKEN")):
            raise DeployError("unset the AWS credential variables: only the named profile may be used")
        self.profile = profile

    def __call__(self, service, operation, *args, body=None):
        command = [service, operation, *args, "--region", REGION]
        if body is None:  # a waiter polls for up to ten minutes
            return aws(*command, profile=self.profile, timeout=660 if operation == "wait" else 60)
        with tempfile.NamedTemporaryFile("w", suffix=".json") as request:
            json.dump(body, request)
            request.flush()
            return aws(*command, "--cli-input-json", "file://" + request.name, profile=self.profile)


def verify_account(cloud, account, region):
    if region != REGION:
        raise DeployError("this deployment exists only in " + REGION)
    if not (len(account) == 12 and account.isdigit()):
        raise DeployError("--account-id must be the 12-digit account number")
    if cloud("sts", "get-caller-identity").get("Account") != account:
        raise DeployError("the profile is signed in to a different account")


@contextlib.contextmanager
def run_record(directory, run_id, even_if_busy=False):
    """The run's ownership record (resource IDs and deadlines; no account, address or secret), locked while used.

    `even_if_busy` is for teardown: a hung or suspended command must not stand between the owner and termination. The
    record is then read without the lock and is not written."""
    directory = pathlib.Path(directory).expanduser()
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    path = directory / (run_id + ".json")
    with open(directory / (run_id + ".lock"), "w") as lock:
        held = True
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            if not even_if_busy:
                raise DeployError("another command is working on this run") from None
            held = False
            print("WARNING: another command is still working on this run. Going on without its lock; run `verify` "
                  "afterwards.", file=sys.stderr)
        record = json.loads(path.read_text()) if path.exists() else {"runId": run_id, "region": REGION}
        yield record, (lambda: write_private(str(path), json.dumps(record, indent=1) + "\n", 0o600)) if held \
            else (lambda: None)
