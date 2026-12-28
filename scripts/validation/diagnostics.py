"""
Failure evidence from an isolated validation project, collected before it is removed.

Only chosen fields are read from `docker inspect` (never the configuration or environment), logs are bounded, and
everything passes through redact() before it is written. The bundle stays outside the repository.
"""
import json, os, re, subprocess, sys, tempfile, time

LOG_LINES = 400
MAX_CHARS = 200_000
STATE = ('{"status":{{json .State.Status}},"exitCode":{{.State.ExitCode}},"oomKilled":{{.State.OOMKilled}},'
         '"error":{{json .State.Error}},"restarts":{{.RestartCount}},"startedAt":{{json .State.StartedAt}},'
         '"finishedAt":{{json .State.FinishedAt}},"memoryLimit":{{.HostConfig.Memory}},'
         '"health":{{if .State.Health}}{{json .State.Health}}{{else}}null{{end}}}')
_PATTERNS = [
    (re.compile(r"eyJ[\w-]{5,}\.[\w-]+\.[\w-]+"), "<jwt>"),
    (re.compile(r"(?i)\bbearer\s+[^\s\"',]+"), "Bearer <redacted>"),
    # key=value, key: value and "key":"value" forms
    (re.compile(r"(?i)((?:password|passwd|pwd|secret|token|signing[-_.]?key|api[-_.]?key|authorization|credential)s?"
                r"[\w.-]{0,20}[\"']?\s*[=:]\s*[\"']?)(?!<)[^\s\"',;}&]+"), r"\1<redacted>"),
    (re.compile(r"(?i)(identified by\s+')[^']*'"), r"\1<redacted>'"),
    (re.compile(r"(jdbc:\w+://|https?://|redis://)[^/\s:@]+:[^/\s@]+@"), r"\1<redacted>@"),
    (re.compile(r"\b(AKIA|ASIA)[0-9A-Z]{16}\b"), "<access-key>"),
    (re.compile(r"[\w.+-]+@[\w-]+(\.[\w-]+)+"), "<email>"),
]


def secrets_from(env_file):
    """The synthetic values of this run, so they can be removed wherever they appear."""
    try:
        with open(env_file) as f:
            pairs = [line.rstrip("\n").partition("=") for line in f]
    except OSError:
        return []
    return sorted((v for k, _, v in pairs if len(v) >= 8 and re.search("PASSWORD|SECRET|KEY", k)), key=len, reverse=True)


def redact(text, secrets=()):
    for value in secrets:
        text = text.replace(value, "<redacted>")
    for pattern, replacement in _PATTERNS:
        text = pattern.sub(replacement, text)
    return text


def _run(args, timeout=60):
    try:
        p = subprocess.run(args, capture_output=True, text=True, errors="replace", timeout=timeout)
        return p.stdout + (p.stderr if p.returncode or args[:2] == ["docker", "logs"] else "")
    except (OSError, subprocess.TimeoutExpired) as e:
        return "<unavailable: %s>\n" % type(e).__name__


def _host():
    out = "load=%.2f %.2f %.2f cpus=%s\n" % (*os.getloadavg(), os.cpu_count())
    out += "docker: " + _run(["docker", "info", "--format", "cpus={{.NCPU}} memTotal={{.MemTotal}}"])
    if sys.platform == "darwin":
        for cmd in (["sysctl", "-n", "vm.swapusage"], ["memory_pressure", "-Q"], ["vm_stat"]):
            out += "$ %s\n%s" % (" ".join(cmd), _run(cmd))
    else:
        for path in ("/proc/meminfo", "/proc/pressure/memory", "/proc/pressure/cpu"):
            out += "$ %s\n%s" % (path, _run(["cat", path]))
    return out + _run(["df", "-h", "/"])


def host_line():
    """One line for the run log: load now and, on macOS, swap in use."""
    line = "load=%.1f/%.1f/%.1f" % os.getloadavg()
    if sys.platform == "darwin":
        line += " swap " + _run(["sysctl", "-n", "vm.swapusage"]).strip()
    return line


def keep_logs(container, env_file, keep_dir):
    """Save a container's state and bounded log before it is removed on purpose."""
    os.makedirs(keep_dir, mode=0o700, exist_ok=True)
    text = "state: %s\n%s" % (_run(["docker", "inspect", "-f", STATE, container]),
                              _run(["docker", "logs", "--timestamps", "--tail", str(LOG_LINES), container]))
    with open(os.path.join(keep_dir, "removed-%s-%d.log" % (container, int(time.time()))), "w") as f:
        f.write(redact(text, secrets_from(env_file))[-MAX_CHARS:])


def collect(project, env_file, since, out_dir=None, keep_dir=None):
    """Write the bundle and return its directory. A failing probe is recorded, never raised."""
    base = out_dir or os.environ.get("E2E_EVIDENCE_DIR") or os.path.join(tempfile.gettempdir(), "e2e-diagnostics")
    target = os.path.join(base, "%s-%d" % (project, int(time.time())))
    os.makedirs(target, mode=0o700, exist_ok=True)
    secrets = secrets_from(env_file)

    def save(name, text):
        with open(os.path.join(target, name), "w") as f:
            f.write(redact(text, secrets)[-MAX_CHARS:])

    label = "label=com.docker.compose.project=" + project
    names = _run(["docker", "ps", "-a", "--filter", label, "--format", "{{.Names}}"]).split()
    save("host.txt", _host())
    if keep_dir and os.path.isdir(keep_dir):
        for name in sorted(os.listdir(keep_dir)):
            with open(os.path.join(keep_dir, name)) as f:
                save(name, f.read())
    states = {}
    for name in names:
        raw = _run(["docker", "inspect", "-f", STATE, name])
        try:
            state = json.loads(raw)
            if state["health"]:
                state["health"]["Log"] = state["health"].get("Log", [])[-3:]
        except ValueError:
            state = {"unavailable": raw[:300]}
        states[name] = state
    save("containers.json", json.dumps(states, indent=1))
    if names:
        save("stats.txt", _run(["docker", "stats", "--no-stream", "--format",
                                "{{.Name}} cpu={{.CPUPerc}} mem={{.MemUsage}} pids={{.PIDs}}", *names]))
    # who stopped, killed or OOM-killed what, and when
    fmt = "{{.Time}} {{.Action}} {{.Actor.Attributes.name}} exit={{.Actor.Attributes.exitCode}} signal={{.Actor.Attributes.signal}}"
    events = ["docker", "events", "--since", str(int(since)), "--until", str(int(time.time()) + 1),
              "--filter", label, "--format", fmt]
    for action in ("start", "die", "kill", "oom", "stop", "restart", "health_status"):
        events += ["--filter", "event=" + action]
    save("events.txt", _run(events))
    for name in names:
        save(name[len(project) + 1:] + ".log", _run(["docker", "logs", "--timestamps", "--tail", str(LOG_LINES), name]))

    kafka, mysql = project + "-kafka-1", project + "-mysql-1"
    save("kafka-lag.txt", _run(["docker", "exec", "-e", "KAFKA_HEAP_OPTS=-Xms16m -Xmx96m", kafka,
                                "/opt/kafka/bin/kafka-consumer-groups.sh", "--bootstrap-server", "kafka:9092",
                                "--describe", "--all-groups"], timeout=90))
    query = " ".join(
        "SELECT '{0}' AS service, status, COUNT(*) AS n, MAX(attempts), MIN(created_at), UTC_TIMESTAMP()"
        " FROM marketplace_{0}.outbox_events GROUP BY status;".format(s) for s in ("order", "inventory", "payment"))
    query += " SELECT id, status, created_at FROM marketplace_order.orders ORDER BY id DESC LIMIT 20;"
    save("outbox-and-orders.txt", _run(["docker", "exec", mysql, "sh", "-c",
                                        'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot --force -B -e "$1"', "sh", query]))
    return target
