#!/usr/bin/env python3
"""
A STAND-IN for the AWS CLI, installed as `aws` on a disposable CI runner only (host_stage.py). It answers the three
calls host preparation and credential renewal make, with random synthetic values, and refuses everything else.
It reaches nothing.
"""
import json, secrets, sys

sys.path.insert(0, "/opt/marketplace/scripts/deploy")

ACCOUNT = "000000000000"


def answer(args):
    command = tuple(args[:2])
    if command == ("sts", "get-caller-identity"):
        return {"Account": ACCOUNT}
    if command == ("sts", "assume-role"):
        mark = secrets.token_hex(8)
        return {"Credentials": {"AccessKeyId": "STANDIN" + mark.upper(), "SecretAccessKey": secrets.token_hex(20),
                                "SessionToken": "standin" + secrets.token_hex(24), "Expiration": "2099-01-01T00:00:00Z"}}
    if command == ("ssm", "get-parameters-by-path"):
        from parameters import parameters
        return {"Parameters": [{"Name": name, "Value": secrets.token_hex(24)} for name in parameters().values()]}
    return None


if __name__ == "__main__":
    found = answer(sys.argv[1:])
    if found is None:
        sys.exit("the stand-in AWS CLI does not answer this call")
    print(json.dumps(found))
