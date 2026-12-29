"""Shared by the deployment scripts: run the AWS CLI without echoing what it returns, and replace files safely."""
import json, os, re, subprocess, tempfile


class DeployError(Exception):
    pass


def access_mode(value):
    """How a run is reached. Saying nothing means the private tunnel: public ingress has to be asked for by name."""
    if value is None:
        return "tunnel"
    if value in ("tunnel", "public"):
        return value
    raise DeployError("unknown access mode: it is 'tunnel' or 'public'")


def aws(*args, profile=None, timeout=60):
    """Returns the parsed JSON answer. On failure only the AWS error code is reported, never the output."""
    command = ["aws", *args, "--output", "json"] + (["--profile", profile] if profile else [])
    what = "aws %s %s" % (args[0], args[1])
    try:  # neither exception may reach the console: both carry what the command wrote
        done = subprocess.run(command, capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        raise DeployError(what + " timed out") from None
    if done.returncode != 0:
        code = re.search(r"An error occurred \(([\w.]+)\)", done.stderr)
        raise DeployError("%s failed: %s" % (what, code.group(1) if code else "no AWS error code"))
    try:
        return json.loads(done.stdout) if done.stdout.strip() else {}
    except ValueError:
        raise DeployError(what + " gave an unreadable answer") from None


def private_memory_directory(path, root="/run"):
    """The directory of `path`, created if needed: under tmpfs-backed `root` and closed to group and others."""
    directory = os.path.dirname(os.path.abspath(path))
    if not os.path.realpath(directory).startswith(os.path.realpath(root) + os.sep):
        raise DeployError("secrets are written only under %s, which is held in memory" % root)
    os.makedirs(directory, mode=0o700, exist_ok=True)
    if os.stat(directory).st_mode & 0o077:
        raise DeployError("%s is open to group or others" % directory)


def write_private(path, text, mode, uid=None, gid=None):
    """Write beside `path`, then rename over it: a reader sees the old content or the new, never a part."""
    handle, temporary = tempfile.mkstemp(dir=os.path.dirname(os.path.abspath(path)), prefix=".next-")
    try:
        with os.fdopen(handle, "w") as f:
            f.write(text)
        if uid is not None:
            os.chown(temporary, uid, gid)
        os.chmod(temporary, mode)
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)
