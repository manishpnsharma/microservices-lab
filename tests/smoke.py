"""Exercise the runnable lab over real HTTP and isolated, file-backed H2 databases."""

import json
import os
import re
import sys
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from shutil import rmtree
from socket import AF_INET, SOCK_STREAM, socket
from tempfile import mkdtemp
from threading import Thread
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from lab import Lab, PORTS, poll, request


def free_ports(count):
    with ExitStack() as listeners:
        sockets = [listeners.enter_context(socket(AF_INET, SOCK_STREAM)) for _ in range(count)]
        for listener in sockets:
            listener.bind(("127.0.0.1", 0))
        return [listener.getsockname()[1] for listener in sockets]


def put(port, order_id, sku="BOOK-101", quantity=1):
    return request(port, f"/orders/{order_id}", "PUT", {"sku": sku, "quantity": quantity})


def order_is(result, code, state):
    return result[0] == code and result[1].get("status") == state


def entries_with_id(log_file, order_id):
    if not log_file.exists():
        return []
    lines = log_file.read_text(encoding="utf-8").splitlines()
    entries = []
    for line in lines:
        if order_id in line:
            try:
                entries.append(json.loads(line))
            except ValueError:
                continue  # A line may still be flushing.
    return entries


@contextmanager
def otlp_receiver():
    received = []

    class Collector(BaseHTTPRequestHandler):
        def do_POST(self):
            if self.path != "/v1/traces":
                self.send_error(404)
                return
            received.append(self.rfile.read(int(self.headers["Content-Length"])))
            self.send_response(200)
            self.send_header("Content-Type", "application/x-protobuf")
            self.end_headers()

        def log_message(self, fmt, *args):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Collector) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server.server_port, received
        finally:
            server.shutdown()
            thread.join()


def run(lab, extra_port, received_spans):
    p = lab.ports
    gateway = p["api-gateway"]
    inventory = p["inventory-service"]
    order_port = p["order-service"]
    payment = p["payment-service"]
    shipping = p["shipping-service"]
    notification = p["notification-service"]

    poll(lambda: request(gateway, f"/orders/{uuid4()}")[0] == 404,
         description="Orders route")
    config = request(p["config-server"], "/order-service/default")[1]
    assert any("downstream.inventory-url" in src["source"] for src in config["propertySources"])
    registry = request(p["discovery-server"], "/eureka/apps")[1]["applications"]["application"]
    assert {name.upper() for name in p if name.endswith("-service")} <= {app["name"] for app in registry}
    assert request(order_port, "/actuator/health/readiness")[0] == 200
    assert request(gateway, f"/internal/reservations/{uuid4()}", "PUT", {})[0] == 404

    lab.wait_for_health(lab.start("catalog-service", extra_port))
    seen = set()

    def two_instances():
        status, product = request(gateway, "/products/BOOK-101")
        if status == 200:
            seen.add(int(product["instance"]))
        return seen == {p["catalog-service"], extra_port}

    poll(two_instances, description="load balancing across both Catalog replicas")
    print("Passed Config Server, Eureka, Gateway access rules and Catalog load balancing.", flush=True)

    valid = str(uuid4())
    initial_book_stock = request(inventory, "/stock/BOOK-101")[1]["available"]
    with ThreadPoolExecutor(max_workers=3) as executor:
        results = list(executor.map(lambda _: put(gateway, valid, quantity=2), range(3)))
    assert all(result[0] in (200, 201, 202) for result in results), results
    poll(lambda: order_is(request(gateway, f"/orders/{valid}"), 200, "CONFIRMED"),
         description="order confirmation")
    assert order_is(put(gateway, valid, quantity=2), 200, "CONFIRMED")
    assert put(gateway, valid, quantity=3)[0] == 409
    assert put(gateway, str(uuid4()), quantity=0)[0] == 400
    assert request(inventory, "/stock/BOOK-101")[1]["available"] == initial_book_stock - 2
    assert request(payment, f"/internal/payments/{valid}")[1]["amountPaise"] == 99_800
    poll(lambda: request(notification, f"/internal/notifications/{valid}")[0] == 200,
         description="first asynchronous notification")
    assert request(shipping, f"/internal/shipments/{valid}")[0] == 200
    saved_notification = request(notification, f"/internal/notifications/{valid}")
    assert request(notification, f"/internal/notifications/{valid}", "PUT") == saved_notification

    declined = str(uuid4())
    decline_stock = request(inventory, "/stock/BOOK-DECLINE")[1]["available"]
    result = put(gateway, declined, "BOOK-DECLINE", 2)
    assert order_is(result, 201, "REJECTED"), result
    assert request(payment, f"/internal/payments/{declined}")[1]["outcome"] == "DECLINED"
    assert request(inventory, f"/internal/reservations/{declined}/release", "PUT")[0] == 200
    assert request(inventory, "/stock/BOOK-DECLINE")[1]["available"] == decline_stock
    assert request(shipping, f"/internal/shipments/{declined}")[0] == 404
    assert order_is(put(gateway, str(uuid4()), quantity=999), 201, "REJECTED")
    assert order_is(put(gateway, str(uuid4()), "UNKNOWN"), 201, "REJECTED")
    print("Passed checkout, concurrent replay, input validation, outbox delivery and compensation.", flush=True)

    direct_logs = lab.logs / f"order-service-{order_port}.log"
    payment_logs = lab.logs / f"payment-service-{payment}.log"
    gateway_logs = lab.logs / f"api-gateway-{gateway}.log"

    def correlated_trace():
        trace_sets = [{entry.get("traceId") for entry in entries_with_id(path, declined)} - {None, ""}
                      for path in (direct_logs, payment_logs, gateway_logs)]
        return set.intersection(*trace_sets)

    trace_ids = poll(correlated_trace, description="a shared trace ID in Gateway, Orders and Payment logs")
    # An OTLP protobuf span holds its 16-byte trace ID as a byte string.
    trace_bytes = [bytes.fromhex(trace_id) for trace_id in trace_ids]
    poll(lambda: any(trace in body for body in received_spans for trace in trace_bytes),
         description="export of the same checkout trace to an HTTP OTLP collector")
    print("Passed JSON logging, W3C trace propagation and OTLP export.", flush=True)

    lab.stop(payment)
    pending = [str(uuid4()) for _ in range(5)]
    for order_id in pending:
        result = put(gateway, order_id)
        assert order_is(result, 202, "PENDING"), result
    metrics = request(order_port, "/actuator/prometheus", accept="text/plain")[1]
    assert re.search(r'resilience4j_circuitbreaker_state\{name="payment",state="open",?\}\s+1\.0', metrics)
    assert "resilience4j_retry_calls_total" in metrics
    lab.wait_for_health(lab.start("payment-service"))
    outstanding = pending[0]
    poll(lambda: order_is(put(gateway, outstanding), 200, "CONFIRMED"),
         description="payment recovery and checkout replay")
    assert request(inventory, "/stock/BOOK-101")[1]["available"] == initial_book_stock - 2 - len(pending)
    for order_id in pending[1:]:
        assert order_is(put(gateway, order_id), 200, "CONFIRMED")
    print("Passed Payment outage, open circuit breaker, metrics and recovery with the same order IDs.", flush=True)

    lab.stop(shipping)
    stranded = str(uuid4())
    result = put(gateway, stranded)
    assert order_is(result, 201, "CONFIRMED"), result
    poll(lambda: any("will retry" in entry["message"] for entry in entries_with_id(direct_logs, stranded)),
         description="a persisted, deferred outbox attempt")
    assert request(notification, f"/internal/notifications/{stranded}")[0] == 404
    lab.stop(order_port)
    lab.wait_for_health(lab.start("order-service"))
    lab.wait_for_health(lab.start("shipping-service"))
    poll(lambda: request(notification, f"/internal/notifications/{stranded}")[0] == 200,
         description="outbox recovery after Orders and Shipping restarts")
    assert request(shipping, f"/internal/shipments/{stranded}")[0] == 200
    poll(lambda: order_is(request(gateway, f"/orders/{stranded}"), 200, "CONFIRMED"),
         description="gateway lookup after the Orders restart")
    print("Passed automatic outbox recovery across application restarts.", flush=True)


if __name__ == "__main__":
    ports = free_ports(len(PORTS) + 1)
    work_dir = mkdtemp(prefix="microservices-smoke-")
    lab = Lab(work_dir, dict(zip(PORTS, ports)))
    with otlp_receiver() as (collector, received):
        os.environ.update(TRACE_EXPORT_ENABLED="true",
                          OTLP_TRACING_ENDPOINT=f"http://127.0.0.1:{collector}/v1/traces")
        try:
            lab.start_all()
            run(lab, ports[-1], received)
        except BaseException:
            print(f"Test logs and databases retained at {work_dir}", flush=True)
            raise
        finally:
            lab.close()
    rmtree(work_dir)
