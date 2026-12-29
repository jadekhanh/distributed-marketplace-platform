#!/usr/bin/env python3
"""
Starts the nine freshly built images together under the production Compose overlay, with MySQL, Redis and Kafka.
CI runners only (it creates containers and volumes and leaves them for the runner to discard).

usage: smoke.py     expects release/<service>:latest in the local Docker daemon
"""
import json, os, subprocess, sys, tempfile, time

from common import ROOT, SERVICES, ReleaseError, env_name, infra_images, summary

sys.path.insert(0, str(ROOT / "scripts" / "validation"))
import check_prod_compose  # noqa: E402  (synthetic values for every required variable)

# dependency order; each service must be healthy before the next one starts
ORDER = ("auth-service", "inventory-service", "payment-service", "notification-service", "seller-service",
         "catalog-service", "cart-service", "review-service", "order-service")


def smoke_env():
    env = check_prod_compose.synthetic_env()
    env["AWS_REGION"] = "us-east-2"
    env.update({name: image["reference"] for name, image in infra_images().items()})
    env.update({env_name(s): "release/%s:latest" % s for s in SERVICES})
    return env


def compose(env_file, *args, capture=False):
    command = ["docker", "compose", "-p", "release-smoke", "--project-directory", str(ROOT), "--env-file", env_file,
               "-f", str(ROOT / "docker-compose.yml"), "-f", str(ROOT / "docker-compose.prod.yml")] + list(args)
    return subprocess.run(command, check=True, capture_output=capture, text=True).stdout


def state(env_file, service):
    container = compose(env_file, "ps", "-a", "-q", service, capture=True).strip()
    if not container:
        raise ReleaseError("%s: no container" % service)
    fmt = "{{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}} {{.RestartCount}} {{.State.OOMKilled}}"
    return subprocess.run(["docker", "inspect", "--format", fmt, container],
                          check=True, capture_output=True, text=True).stdout.split()


def wait_healthy(env_file, service, timeout=240):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        status, health, restarts, oom = state(env_file, service)
        if restarts != "0" or oom == "true":
            raise ReleaseError("%s: restarted %s times, OOM killed %s" % (service, restarts, oom))
        if health == "healthy":
            return
        time.sleep(3)
    raise ReleaseError("%s: not healthy within %d s" % (service, timeout))


def require_validated(expected):
    """What gets started is what was archived and validated: same image ID as in the archive."""
    for service in SERVICES:
        found = subprocess.run(["docker", "image", "inspect", "--format", "{{.Id}}", "release/%s:latest" % service],
                               check=True, capture_output=True, text=True).stdout.strip()
        if found not in (expected[service]["config"], expected[service]["digest"]):
            sys.exit("FAILED: the loaded %s image is not the validated archive" % service)


def main():
    if os.environ.get("GITHUB_ACTIONS") != "true":
        sys.exit("refusing to run outside a CI runner: it would create containers and volumes on this machine")
    require_validated(json.loads(os.environ["EXPECTED_IMAGES"]))
    with tempfile.NamedTemporaryFile("w", suffix=".env") as f:
        f.write("".join("%s=%s\n" % kv for kv in smoke_env().items()))
        f.flush()
        current = None
        try:
            compose(f.name, "pull", "--quiet", "mysql", "redis", "kafka")
            for current in ORDER:
                started = time.monotonic()
                compose(f.name, "up", "-d", "--pull", "never", current)
                wait_healthy(f.name, current)
                print("healthy: %s (%.0f s)" % (current, time.monotonic() - started), flush=True)
            time.sleep(30)
            for current in ORDER + ("mysql", "redis", "kafka"):  # all still healthy together, none restarted
                wait_healthy(f.name, current, timeout=60)
            stats = subprocess.run(["docker", "stats", "--no-stream", "--format", "| {{.Name}} | {{.MemUsage}} |"],
                                   check=True, capture_output=True, text=True).stdout
            disk = subprocess.run(["df", "-h", "/"], check=True, capture_output=True, text=True).stdout
            summary("All nine services healthy together\n\n| container | memory |\n|---|---|\n%s\n```\n%s```" % (stats, disk))
            print(stats + disk)
        except (ReleaseError, subprocess.CalledProcessError) as e:
            if current:  # synthetic credentials only, on a discarded runner
                subprocess.run(["docker", "ps", "-a"])
                try:
                    compose(f.name, "logs", "--tail", "60", current)
                except subprocess.CalledProcessError:
                    pass
            sys.exit("FAILED: %s" % e)
    print("OK: nine services and three dependencies healthy under the production overlay")


if __name__ == "__main__":
    main()
