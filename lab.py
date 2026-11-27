"""Start the packaged services locally without Docker. Use Python 3.9+."""

import argparse
import json
import os
import subprocess
import sys
from collections import deque
from pathlib import Path
from shutil import which
from time import monotonic, sleep
from urllib.error import HTTPError
from urllib.request import ProxyHandler, Request, build_opener

ROOT = Path(__file__).resolve().parent
LOCAL_HTTP = build_opener(ProxyHandler({}))
PORTS = {
    "config-server": 8888,
    "discovery-server": 8761,
    "api-gateway": 8080,
    "inventory-service": 8081,
    "order-service": 8082,
    "catalog-service": 8083,
    "payment-service": 8084,
    "shipping-service": 8085,
    "notification-service": 8086,
}
INFRASTRUCTURE = ("config-server", "discovery-server")
BUSINESS_SERVICES = tuple(service for service in PORTS if service not in (*INFRASTRUCTURE, "api-gateway"))
DEFAULT_STARTUP_TIMEOUT = 240 if os.name == "nt" else 75
DEFAULT_STARTUP_PARALLELISM = 2 if os.name == "nt" else len(BUSINESS_SERVICES)


def java_executable():
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        executable = Path(java_home) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if not executable.is_file():
            raise FileNotFoundError(f"JAVA_HOME does not point to a JDK with {executable}.")
        return str(executable.resolve())
    executable = which("java")
    if executable is None:
        raise FileNotFoundError("Java was not found. Set JAVA_HOME to a JDK 21 or newer.")
    return executable


def request(port, path, method="GET", payload=None, accept="application/json"):
    body = json.dumps(payload).encode() if payload is not None else None
    req = Request(f"http://127.0.0.1:{port}{path}", data=body, method=method,
                  headers={"Accept": accept, "Content-Type": "application/json"})
    try:
        with LOCAL_HTTP.open(req, timeout=15) as response:
            content = response.read().decode()
            return response.status, json.loads(content) if accept == "application/json" else content
    except HTTPError as response:
        content = response.read().decode()
        try:
            return response.code, json.loads(content)
        except ValueError:
            return response.code, content


def poll(check, seconds=75, description="condition"):
    deadline = monotonic() + seconds
    while monotonic() < deadline:
        try:
            result = check()
            if result:
                return result
        except OSError:
            pass
        sleep(0.35)
    raise TimeoutError(f"Timed out waiting for {description}")


class Lab:
    def __init__(self, work_dir=ROOT, ports=None, startup_timeout=DEFAULT_STARTUP_TIMEOUT,
                 startup_parallelism=DEFAULT_STARTUP_PARALLELISM):
        self.work_dir = Path(work_dir).resolve()
        self.logs = self.work_dir / "logs"
        self.logs.mkdir(parents=True, exist_ok=True)
        self.ports = PORTS.copy() if ports is None else ports.copy()
        self.java = java_executable()
        self.startup_timeout = startup_timeout
        self.startup_parallelism = startup_parallelism
        self.processes = {}

    def start(self, service, port=None, extra_options=()):
        port = self.ports[service] if port is None else port
        jar = ROOT / service / "target" / f"{service}-1.0.0.jar"
        if not jar.is_file():
            raise FileNotFoundError(f"{jar} is missing. Run mvn package from the project root.")
        env = os.environ.copy()
        env.update(CONFIG_REPO_URI=(ROOT / "config-repo").as_uri(),
                   CONFIG_SERVER_URL=f"http://127.0.0.1:{self.ports['config-server']}",
                   EUREKA_URL=f"http://127.0.0.1:{self.ports['discovery-server']}/eureka/",
                   LAB_LOG_DIR=str(self.logs), LAB_DATA_DIR=str(self.work_dir / "data"))
        logfile = self.logs / f"{service}-{port}.console"
        with logfile.open("ab") as output:
            log_start = output.tell()
            process = subprocess.Popen(
                [self.java, "-Xmx192m", "-XX:ActiveProcessorCount=2", "-jar", str(jar),
                 f"--server.port={port}", *extra_options],
                cwd=self.work_dir, env=env, stdout=output, stderr=subprocess.STDOUT,
            )
        self.processes[port] = (process, logfile, log_start)
        return port

    def wait_for_health(self, port):
        process, logfile, log_start = self.processes[port]
        service = logfile.stem.rsplit("-", 1)[0]

        def startup_error(reason):
            with logfile.open("rb") as stream:
                stream.seek(log_start)
                recent = b"".join(deque(stream, maxlen=20)).decode("utf-8", errors="replace").strip()
            context = f"{service} on port {port} {reason}.\nJava: {self.java}\nLog: {logfile}"
            return RuntimeError(f"{context}\n\n{recent}" if recent else context)

        def healthy():
            exit_code = process.poll()
            if exit_code is not None:
                raise startup_error(f"exited with code {exit_code}")
            try:
                status, body = request(port, "/actuator/health")
            except json.JSONDecodeError:
                return False
            return status == 200 and isinstance(body, dict) and body.get("status") == "UP"

        try:
            poll(healthy, seconds=self.startup_timeout, description=f"health endpoint at port {port}")
        except TimeoutError as error:
            raise startup_error(f"did not become healthy within {self.startup_timeout}s") from error

    def start_all(self):
        for service in INFRASTRUCTURE:
            self.start_batch((service,))
        for offset in range(0, len(BUSINESS_SERVICES), self.startup_parallelism):
            self.start_batch(BUSINESS_SERVICES[offset:offset + self.startup_parallelism])
        self.start_batch(("api-gateway",))
        self.wait_for_routes()

    def start_batch(self, services):
        print(f"Starting {', '.join(services)} ...", flush=True)
        for port in [self.start(service) for service in services]:
            self.wait_for_health(port)

    def wait_for_routes(self):
        gateway = self.ports["api-gateway"]

        def ready():
            return (request(gateway, "/products/BOOK-101")[0] == 200
                    and request(gateway, "/stock/BOOK-101")[0] == 200)

        poll(ready, seconds=self.startup_timeout, description="gateway routes to resolve through Eureka")

    def stop(self, port):
        process, _, _ = self.processes.pop(port)
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=12)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()

    def close(self):
        for port in reversed(tuple(self.processes)):
            self.stop(port)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config-port", type=int, default=PORTS["config-server"],
                        help="Config Server port (default: %(default)s)")
    parser.add_argument("--startup-timeout", type=int, default=DEFAULT_STARTUP_TIMEOUT,
                        help="Seconds to wait for each app or gateway routing (default: %(default)s)")
    parser.add_argument("--startup-parallelism", type=int, default=DEFAULT_STARTUP_PARALLELISM,
                        help="Business services to launch at once (default: %(default)s)")
    args = parser.parse_args()
    ports = PORTS.copy()
    ports["config-server"] = args.config_port
    if not 1 <= args.config_port <= 65535 or len(set(ports.values())) != len(ports):
        parser.error("--config-port must be between 1 and 65535 and distinct from the other lab ports")
    if args.startup_timeout < 1 or args.startup_parallelism < 1:
        parser.error("--startup-timeout and --startup-parallelism must be positive")
    lab = None
    try:
        lab = Lab(ports=ports, startup_timeout=args.startup_timeout,
                  startup_parallelism=args.startup_parallelism)
        lab.start_all()
        print("Ready. Gateway http://127.0.0.1:8080 | Eureka http://127.0.0.1:8761", flush=True)
        print(f"Config Server http://127.0.0.1:{args.config_port}", flush=True)
        print(f"Logs: {lab.logs}", flush=True)
        while True:
            sleep(1)
    except KeyboardInterrupt:
        pass
    except (OSError, RuntimeError) as error:
        print(error, file=sys.stderr)
        sys.exit(1)
    finally:
        if lab is not None:
            lab.close()
