#!/usr/bin/env python3
"""
Host side, as root: assume the catalog image role with the instance role and write its temporary credentials to
<directory>/credentials, readable only by the container user. Run by a systemd timer. On failure the previous
file stays, the exit status is 1, and nothing secret is printed.
"""
import argparse, os, sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import DeployError, aws, write_private
from parameters import REGION


def refresh(role_arn, directory, uid, gid):
    answer = aws("sts", "assume-role", "--region", REGION, "--role-arn", role_arn,
                 "--role-session-name", "catalog-images", "--duration-seconds", "3600")  # the role-chaining maximum
    c = answer["Credentials"]
    write_private(os.path.join(directory, "credentials"),
                  "[default]\naws_access_key_id = %s\naws_secret_access_key = %s\naws_session_token = %s\n"
                  % (c["AccessKeyId"], c["SecretAccessKey"], c["SessionToken"]), 0o400, uid, gid)
    return c["Expiration"]


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--role-arn", required=True)
    p.add_argument("--directory", default="/run/marketplace/aws")
    p.add_argument("--uid", type=int, default=10001)
    p.add_argument("--gid", type=int, default=10001)
    a = p.parse_args()
    try:
        print("credentials renewed, valid until %s" % refresh(a.role_arn, a.directory, a.uid, a.gid))
    except (DeployError, OSError, KeyError) as e:
        sys.exit("credential renewal failed: %s" % (e if isinstance(e, DeployError) else type(e).__name__))


if __name__ == "__main__":
    main()
