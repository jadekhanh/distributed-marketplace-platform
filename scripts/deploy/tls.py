#!/usr/bin/env python3
"""
Host side, as root: the proxy's certificate for the instance's public IP address.

  tls.py private-ca --ip A             a certificate from a one-off private CA (also what the proxy starts with)
  tls.py issue --ip A --staging        rehearse HTTP-01 against Let's Encrypt staging; installs nothing
  tls.py issue --ip A                  issue from Let's Encrypt, install, reload the proxy, verify
  tls.py verify --ip A [--cafile F]    a verified TLS connection to the local proxy, as a client would make it
  tls.py remove                        delete certificates, keys and the ACME account

Port 80 must be open while `issue` runs: scripts/deploy/certificate.py does that from the owner's side.
"""
import argparse, ipaddress, os, pathlib, shutil, socket, ssl, subprocess, sys, tempfile, time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import DeployError, write_private

TLS = pathlib.Path("/etc/marketplace/tls")
ACME = pathlib.Path("/var/lib/marketplace/acme")
LETSENCRYPT = pathlib.Path("/etc/marketplace/letsencrypt")
ACCESS = pathlib.Path("/etc/marketplace/access")  # written by host.py on every deployment
PROXY_GID = 101
CERTBOT = "certbot/certbot:v5.12.1@sha256:413b8d8eecba42541b89c2e0fa9bcc858ac110447371a7f4fd79b789283344dc"


def address(text):
    try:
        ip = ipaddress.ip_address(text)
    except ValueError:
        raise DeployError("--ip is not an address") from None
    if ip.version != 4:
        raise DeployError("--ip must be IPv4")
    return str(ip)


def run(*command):
    done = subprocess.run(command, capture_output=True, text=True, timeout=300)
    if done.returncode != 0:
        print(done.stdout[-2000:], done.stderr[-2000:], sep="\n", file=sys.stderr)
        raise DeployError("%s failed" % command[0])
    return done.stdout


def install(certificate, key, directory=TLS, gid=PROXY_GID):
    """Readable by root and the proxy's group only; each file is replaced whole."""
    directory.mkdir(parents=True, exist_ok=True)
    os.chmod(directory, 0o750)
    if gid is not None:
        os.chown(directory, 0, gid)
    for name, text in (("privkey.pem", key), ("fullchain.pem", certificate)):
        write_private(str(directory / name), text, 0o640, None if gid is None else 0, gid)


def private_ca(ip, directory=TLS, gid=PROXY_GID):
    """A CA that may sign for this one address, used once: its key never leaves a temporary directory."""
    with tempfile.TemporaryDirectory() as tmp:
        t = pathlib.Path(tmp)
        (t / "ca.cnf").write_text(
            "[req]\ndistinguished_name=dn\nprompt=no\nx509_extensions=ca\n[dn]\nCN=marketplace demo CA\n[ca]\n"
            "basicConstraints=critical,CA:TRUE,pathlen:0\nkeyUsage=critical,keyCertSign\n"
            "subjectKeyIdentifier=hash\nnameConstraints=critical,permitted;IP:%s/255.255.255.255\n" % ip)
        (t / "leaf.cnf").write_text(
            "[leaf]\nbasicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature\n"
            "extendedKeyUsage=serverAuth\nauthorityKeyIdentifier=keyid\nsubjectAltName=IP:%s\n" % ip)
        key = ["-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes"]
        run("openssl", "req", "-x509", *key, "-config", str(t / "ca.cnf"), "-days", "2",
            "-keyout", str(t / "ca.key"), "-out", str(t / "ca.pem"))
        run("openssl", "req", "-new", *key, "-subj", "/CN=%s" % ip, "-keyout", str(t / "leaf.key"),
            "-out", str(t / "leaf.csr"))
        run("openssl", "x509", "-req", "-in", str(t / "leaf.csr"), "-CA", str(t / "ca.pem"), "-CAkey",
            str(t / "ca.key"), "-set_serial", str(int.from_bytes(os.urandom(8), "big")), "-days", "2",
            "-extfile", str(t / "leaf.cnf"), "-extensions", "leaf", "-out", str(t / "leaf.pem"))
        ca = (t / "ca.pem").read_text()
        install((t / "leaf.pem").read_text(), (t / "leaf.key").read_text(), directory, gid)
    write_private(str(directory / "ca.pem"), ca, 0o644)
    return ca


def certbot_command(ip, staging):
    return ["docker", "run", "--rm",
            "-v", "%s:/etc/letsencrypt" % LETSENCRYPT, "-v", "%s:/var/www/acme" % ACME, CERTBOT,
            "certonly", "--non-interactive", "--agree-tos", "--register-unsafely-without-email",
            "--webroot", "--webroot-path", "/var/www/acme", "--preferred-profile", "shortlived",
            "--ip-address", ip, "--cert-name", "demo-staging" if staging else "demo"] + (["--staging"] if staging else [])


def check_address(certificate, ip):
    """openssl's exit status does not say whether the address matched, so its answer is read."""
    if "does match" not in run("openssl", "x509", "-in", str(certificate), "-noout", "-checkip", ip):
        raise DeployError("the issued certificate is not for %s" % ip)


def reload_proxy():
    ids = run("docker", "ps", "-q", "--filter", "label=com.docker.compose.service=proxy").split()
    if len(ids) != 1:
        raise DeployError("expected one running proxy, found %d" % len(ids))
    run("docker", "kill", "--signal", "HUP", ids[0])


def verify(ip, cafile=None, connect=("127.0.0.1", 443), attempts=10, sleep=time.sleep):
    """Certificate chain and IP address both checked; verification is never switched off."""
    context = ssl.create_default_context(cafile=cafile)
    for attempt in range(attempts):
        try:
            with socket.create_connection(connect, timeout=5) as raw:
                with context.wrap_socket(raw, server_hostname=ip) as tls:
                    return tls.getpeercert()["notAfter"]
        except (OSError, ssl.SSLError) as e:
            if attempt == attempts - 1:
                raise DeployError("no verified TLS connection: %s" % getattr(e, "verify_message", type(e).__name__))
            sleep(1)


def require_public():
    """No Certbot and no request to Let's Encrypt unless this host was deployed with --access public."""
    if not ACCESS.exists() or ACCESS.read_text().strip() != "public":
        raise DeployError("this host is not a public-access deployment: no certificate is requested")


def issue(ip, staging):
    require_public()
    for directory in (ACME, LETSENCRYPT):
        directory.mkdir(parents=True, exist_ok=True)
    os.chmod(LETSENCRYPT, 0o700)
    os.chmod(ACME, 0o755)
    run(*certbot_command(ip, staging))
    live = LETSENCRYPT / "live" / ("demo-staging" if staging else "demo")
    check_address(live / "cert.pem", ip)
    if staging:
        return "staging issuance worked; nothing was installed"
    install((live / "fullchain.pem").read_text(), (live / "privkey.pem").read_text())
    reload_proxy()
    return "installed and verified, valid until %s" % verify(ip)


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("action", choices=("private-ca", "issue", "verify", "remove"))
    p.add_argument("--ip")
    p.add_argument("--staging", action="store_true")
    p.add_argument("--cafile")
    a = p.parse_args(argv)
    try:
        if a.action == "remove":
            for directory in (TLS, LETSENCRYPT, ACME):
                shutil.rmtree(directory, ignore_errors=True)
            print("certificates, keys and ACME account removed")
            return
        ip = address(a.ip or "")
        if a.action == "private-ca":
            ACME.mkdir(parents=True, exist_ok=True)
            os.chmod(ACME, 0o755)
            print(private_ca(ip), end="")  # the CA certificate is public: give this to the client
        elif a.action == "issue":
            print(issue(ip, a.staging))
        else:
            print("verified, valid until %s" % verify(ip, a.cafile))
    except (DeployError, OSError) as e:
        sys.exit("FAILED: %s" % e)


if __name__ == "__main__":
    main()
