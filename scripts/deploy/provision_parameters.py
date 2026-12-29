#!/usr/bin/env python3
"""
Owner side: create the project's SecureString parameters with fresh random values, or remove them at teardown.
Without --apply it only lists names and calls nothing. An existing parameter is kept, never overwritten.
Values are generated in memory, passed to the CLI in a private temporary file, and never printed.

  provision_parameters.py create --profile NAME [--apply]
  provision_parameters.py delete --profile NAME [--apply]
"""
import argparse, json, os, secrets, sys, tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import DeployError, aws
from parameters import REGION, parameters


def create(name, profile):
    with tempfile.NamedTemporaryFile("w", suffix=".json") as request:  # created with mode 600
        json.dump({"Name": name, "Value": secrets.token_urlsafe(48), "Type": "SecureString", "Tier": "Standard",
                   "Tags": [{"Key": "Project", "Value": "marketplace-temp"}]}, request)
        request.flush()
        try:
            aws("ssm", "put-parameter", "--region", REGION, "--cli-input-json", "file://" + request.name,
                profile=profile)
        except DeployError as e:
            if "ParameterAlreadyExists" not in str(e):
                raise
            return "kept (already exists)"
    return "created"


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("action", choices=("create", "delete"))
    p.add_argument("--profile", required=True)
    p.add_argument("--apply", action="store_true")
    a = p.parse_args(argv)
    names = sorted(parameters().values())
    if not a.apply:
        print("\n".join(names))
        print("dry run: would %s these %d parameters in %s" % (a.action, len(names), REGION))
        return
    try:
        if a.action == "create":
            for name in names:
                print(name, create(name, a.profile))
        else:
            for start in range(0, len(names), 10):  # the API takes ten names at a time
                answer = aws("ssm", "delete-parameters", "--region", REGION, "--names", *names[start:start + 10],
                             profile=a.profile)
                for name in answer.get("DeletedParameters", []):
                    print(name, "deleted")
                for name in answer.get("InvalidParameters", []):
                    print(name, "was not there")
    except DeployError as e:
        sys.exit("FAILED: %s" % e)


if __name__ == "__main__":
    main()
