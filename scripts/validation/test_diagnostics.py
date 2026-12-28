#!/usr/bin/env python3
"""Redaction of the diagnostic bundle. Needs no Docker."""
import os, sys, tempfile, unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import diagnostics


class RedactionTest(unittest.TestCase):
    def test_credential_forms_are_removed(self):
        jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJl"
        for line in ("Authorization: Bearer %s" % jwt, "token %s rejected" % jwt, "password=hunter2hunter2",
                     '{"password":"hunter2hunter2"}', "MYSQL_ROOT_PASSWORD: hunter2hunter2",
                     "CREATE USER x IDENTIFIED BY 'hunter2hunter2'", "jdbc:mysql://app:hunter2hunter2@mysql/db",
                     "internal-auth.signing-key=hunter2hunter2"):
            out = diagnostics.redact(line)
            self.assertNotIn("hunter2", out, line)
            self.assertNotIn(jwt, out, line)

    def test_known_values_are_removed_wherever_they_appear(self):
        with tempfile.NamedTemporaryFile("w", delete=False) as f:
            f.write("JWT_SECRET=zzzzzzzz-synthetic-value\nAWS_REGION=us-east-2\n")
        try:
            secrets = diagnostics.secrets_from(f.name)
        finally:
            os.unlink(f.name)
        self.assertEqual(["zzzzzzzz-synthetic-value"], secrets)
        self.assertEqual("x <redacted> us-east-2", diagnostics.redact("x zzzzzzzz-synthetic-value us-east-2", secrets))

    def test_ordinary_evidence_survives(self):
        line = "OOMKilled=false exit=137 order 4 status=PENDING lag=3 key=order-placed:4"
        self.assertEqual(line, diagnostics.redact(line))

    def test_environment_is_never_inspected(self):
        self.assertNotIn(".Config", diagnostics.STATE)
        self.assertNotIn("Env", diagnostics.STATE)


if __name__ == "__main__":
    unittest.main()
