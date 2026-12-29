#!/usr/bin/env python3
"""
Host side, as root: read every project parameter and write the Compose env file (mode 600) on tmpfs.
Fails, naming only variables, if one is missing or unusable. Prints no value.

  render_env.py [--output /run/marketplace/env/secrets.env]
"""
import argparse, os, re, sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import DeployError, aws, private_memory_directory, write_private
from parameters import PREFIX, REGION, parameters

# no quote, $, space or newline: safe unquoted in an env file, and accepted by scripts/mysql/init-accounts.sh
VALUE = re.compile(r"[A-Za-z0-9+/=_-]{32,}\Z")


def render(found):
    wanted = parameters()
    missing = sorted(v for v, name in wanted.items() if name not in found)
    if missing:
        raise DeployError("parameters missing for: " + ", ".join(missing))
    bad = sorted(v for v, name in wanted.items() if not VALUE.match(found[name]))
    if bad:
        raise DeployError("unusable value for: " + ", ".join(bad))
    if len({found[name] for name in wanted.values()}) != len(wanted):
        raise DeployError("two parameters hold the same value")
    return "".join("%s=%s\n" % (v, found[name]) for v, name in wanted.items())


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--output", default="/run/marketplace/env/secrets.env")
    p.add_argument("--profile", help="only for a run outside the instance")
    a = p.parse_args()
    try:
        private_memory_directory(a.output)  # before anything is read
        answer = aws("ssm", "get-parameters-by-path", "--region", REGION, "--path", PREFIX, "--recursive",
                     "--with-decryption", profile=a.profile)
        write_private(a.output, render({x["Name"]: x["Value"] for x in answer["Parameters"]}), 0o600)
        print("wrote %d variables to %s" % (len(parameters()), a.output))
    except (DeployError, OSError) as e:
        sys.exit("FAILED: %s" % e)


if __name__ == "__main__":
    main()
