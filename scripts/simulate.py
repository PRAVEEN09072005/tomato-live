#!/usr/bin/env python3
"""
Tomato Live standalone load simulator.

Drives a running Tomato Live backend through the public HTTP API:

  * 100 rider actors (via the gated /api/eval/actors hook when enabled, otherwise
    via public /api/auth/register) that ping their moving GPS position every 5s
    and continuously poll /api/riders/{id}/offers.
  * 200 orders: create -> signed payment.succeeded webhook -> restaurant ACCEPTED
    -> READY (async dispatch) -> nearest rider offer -> accept or reject ->
    PICKED_UP -> DELIVERED.

Only the Python standard library is required. Example:

    python scripts/simulate.py --base-url http://localhost:8080
    ./scripts/simulate          # bash/sh launcher
    .\\scripts\\simulate.ps1    # PowerShell launcher

The process exits 0 only when every order reaches DELIVERED before --timeout.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import math
import os
import random
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from typing import Any, Dict, List, Optional, Tuple

RESTAURANT_LAT = 12.9716
RESTAURANT_LNG = 77.5946
DEFAULT_PASSWORD = "Password123!"


# ---------------------------------------------------------------------------
# Tiny HTTP client (stdlib only)
# ---------------------------------------------------------------------------

def join_url(base_url: str, path: str) -> str:
    return base_url.rstrip("/") + path


def http_json(
    method: str,
    url: str,
    body: Any = None,
    headers: Optional[Dict[str, str]] = None,
    raw_body: Optional[bytes] = None,
    timeout: float = 20.0,
) -> Tuple[int, Any]:
    """Performs one HTTP request and returns (status, parsed_json_or_text)."""
    request_headers = dict(headers or {})
    data: Optional[bytes] = None
    if raw_body is not None:
        data = raw_body
    elif body is not None:
        data = json.dumps(body, separators=(",", ":")).encode("utf-8")
        request_headers.setdefault("Content-Type", "application/json")
    request = urllib.request.Request(url, data=data, headers=request_headers, method=method)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            payload = response.read().decode("utf-8", errors="replace")
            status = response.status
    except urllib.error.HTTPError as error:
        payload = error.read().decode("utf-8", errors="replace")
        status = error.code
    except urllib.error.URLError as error:
        raise RuntimeError(f"{method} {url} failed: {error}") from error

    if not payload:
        return status, None
    try:
        return status, json.loads(payload)
    except json.JSONDecodeError:
        return status, payload


def error_summary(data: Any) -> str:
    if isinstance(data, dict):
        error = data.get("error")
        if isinstance(error, dict):
            return f"{error.get('code')}: {error.get('message')}"
    return str(data)[:240]


# ---------------------------------------------------------------------------
# Shared state
# ---------------------------------------------------------------------------

@dataclass
class Rider:
    index: int
    email: str
    token: str
    actor_id: str
    base_lat: float
    base_lng: float


class Metrics:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        self.counts: Counter[str] = Counter()
        self.errors: List[str] = []
        self.placed_order_ids: List[str] = []

    def bump(self, key: str, amount: int = 1) -> None:
        with self._lock:
            self.counts[key] += amount

    def error(self, label: str, detail: Any) -> None:
        with self._lock:
            self.errors.append(f"{label}: {detail}")
            self.counts["errors"] += 1

    def add_order(self, order_id: str) -> None:
        with self._lock:
            self.placed_order_ids.append(order_id)

    def snapshot(self) -> Tuple[Counter[str], List[str], List[str]]:
        with self._lock:
            return Counter(self.counts), list(self.errors), list(self.placed_order_ids)


# ---------------------------------------------------------------------------
# API operations
# ---------------------------------------------------------------------------

def login(base_url: str, email: str, password: str) -> Dict[str, Any]:
    status, data = http_json("POST", join_url(base_url, "/api/auth/login"), {"email": email, "password": password})
    if status != 200 or not isinstance(data, dict) or not data.get("token"):
        raise RuntimeError(f"login failed for {email}: HTTP {status} {error_summary(data)}")
    return data


def provision_riders(
    base_url: str,
    count: int,
    capacity: int,
    password: str,
    run_id: str,
    eval_hooks: bool,
) -> List[Dict[str, Any]]:
    """Creates rider actors using the eval hook when possible, else public registration."""
    actors: List[Dict[str, Any]] = []
    if eval_hooks:
        status, data = http_json(
            "POST",
            join_url(base_url, "/api/eval/actors"),
            {
                "role": "rider",
                "count": count,
                "capacity": capacity,
                "vehicle_type": "BIKE",
                "full_name": "Sim Rider",
            },
        )
        if status == 201 and isinstance(data, dict):
            if isinstance(data.get("actors"), list) and len(data["actors"]) == count:
                actors = data["actors"]
            elif "token" in data and count == 1:
                actors = [data]
            else:
                actors = []
        elif status not in (404, 400, 403):
            raise RuntimeError(f"eval actor provisioning failed: HTTP {status} {error_summary(data)}")
        elif status == 404:
            print("[sim] eval hook disabled (404); falling back to /api/auth/register", flush=True)
        elif status == 403:
            print("[sim] eval hook forbidden (403); falling back to /api/auth/register", flush=True)

    if len(actors) == count:
        return actors

    print(f"[sim] registering {count} riders through /api/auth/register", flush=True)
    actors = []
    for index in range(count):
        email = f"sim-{run_id}-rider-{index:03d}@tomatolive.test"
        status, data = http_json(
            "POST",
            join_url(base_url, "/api/auth/register"),
            {
                "role": "rider",
                "email": email,
                "password": password,
                "full_name": f"Sim Rider {index:03d}",
                "capacity": capacity,
                "vehicle_type": "BIKE",
            },
        )
        if status != 201 or not isinstance(data, dict) or not data.get("token"):
            raise RuntimeError(f"rider registration failed: HTTP {status} {error_summary(data)}")
        actors.append(data)
    return actors


def build_riders(actors: List[Dict[str, Any]]) -> List[Rider]:
    riders: List[Rider] = []
    total = max(1, len(actors))
    for index, actor in enumerate(actors):
        email = str(actor.get("email", ""))
        actor_id = str(actor.get("id") or actor.get("actor_id") or actor.get("rider_id"))
        token = str(actor["token"])
        # Spread riders on rings around the restaurant (roughly 0.3-1.5 km), all inside the
        # default 5 km dispatch radius.
        angle = (2.0 * math.pi * index) / total
        radius_deg = 0.003 + 0.0011 * (index % 10)
        base_lat = RESTAURANT_LAT + radius_deg * math.sin(angle)
        base_lng = RESTAURANT_LNG + (radius_deg * math.cos(angle)) / math.cos(math.radians(RESTAURANT_LAT))
        riders.append(Rider(index=index, email=email, token=token, actor_id=actor_id,
                            base_lat=base_lat, base_lng=base_lng))
    return riders


def rider_position(rider: Rider, phase: float, moving: bool) -> Tuple[float, float]:
    if not moving:
        return rider.base_lat, rider.base_lng
    # Small continuous drift keeps positions inside the dispatch radius while moving.
    lat = rider.base_lat + 0.0008 * math.sin(phase)
    lng = rider.base_lng + 0.0008 * math.cos(phase * 0.9)
    return round(lat, 6), round(lng, 6)


def auth_headers(token: str) -> Dict[str, str]:
    return {"Authorization": f"Bearer {token}"}


def place_order(base_url: str, customer_token: str, restaurant_id: str, key: str) -> Tuple[int, Any]:
    body = {
        "restaurant_id": restaurant_id,
        "delivery_address": "Simulated delivery address, Bengaluru",
        "delivery_lat": RESTAURANT_LAT + 0.006,
        "delivery_lng": RESTAURANT_LNG + 0.007,
        "items": [
            {"name": "Sim Margherita", "quantity": 2, "unit_price": 9.75},
            {"name": "Sim Lemonade", "quantity": 1, "unit_price": 2.50},
        ],
        "notes": "simulated order",
    }
    headers = auth_headers(customer_token)
    headers["Idempotency-Key"] = key
    return http_json("POST", join_url(base_url, "/api/orders"), body, headers)


def send_payment_webhook(
    base_url: str,
    order_id: str,
    event_id: str,
    webhook_secret: str,
) -> Tuple[int, Any]:
    payload = {
        "event_id": event_id,
        "type": "payment.succeeded",
        "order_id": order_id,
        "payment_reference": f"pay_{event_id}",
        "amount": 2199,
    }
    raw = json.dumps(payload, separators=(",", ":")).encode("utf-8")
    timestamp = int(time.time())
    signing_input = f"{timestamp}.".encode("utf-8") + raw
    signature = hmac.new(webhook_secret.encode("utf-8"), signing_input, hashlib.sha256).hexdigest()
    return http_json(
        "POST",
        join_url(base_url, "/api/payments/webhook"),
        raw_body=raw,
        headers={
            "Content-Type": "application/json",
            "X-Signature": f"t={timestamp},v1={signature}",
        },
    )


def change_status(base_url: str, token: str, order_id: str, status: str) -> Tuple[int, Any]:
    return http_json(
        "POST",
        join_url(base_url, f"/api/orders/{order_id}/status"),
        {"status": status},
        auth_headers(token),
    )


def api_error_code(data: Any) -> str:
    if isinstance(data, dict) and isinstance(data.get("error"), dict):
        return str(data["error"].get("code", ""))
    return ""


# ---------------------------------------------------------------------------
# Simulator loops
# ---------------------------------------------------------------------------

class Simulator:
    def __init__(self, args: argparse.Namespace) -> None:
        self.args = args
        self.base_url = args.base_url.rstrip("/")
        self.metrics = Metrics()
        self.stop_event = threading.Event()
        self.restaurant_token = ""
        self.delivery_pool = ThreadPoolExecutor(max_workers=max(16, args.workers),
                                                thread_name_prefix="sim-delivery")

    def run(self) -> int:
        args = self.args
        run_id = uuid.uuid4().hex[:8]
        started_at = time.monotonic()

        print(f"[sim] Tomato Live simulator run={run_id} base_url={self.base_url} "
              f"orders={args.orders} riders={args.riders} capacity={args.capacity} "
              f"reject_rate={args.reject_rate}", flush=True)

        customer = login(self.base_url, args.customer_email, args.password)
        restaurant = login(self.base_url, args.restaurant_email, args.password)
        restaurant_id = str(restaurant.get("restaurant_id") or restaurant.get("id"))
        self.restaurant_token = str(restaurant["token"])
        print(f"[sim] authenticated customer={customer['id']} restaurant={restaurant_id}", flush=True)

        actors = provision_riders(self.base_url, args.riders, args.capacity, args.password,
                                  run_id, not args.no_eval_hooks)
        riders = build_riders(actors)
        print(f"[sim] provisioned {len(riders)} riders", flush=True)

        # Initial ping for every rider so dispatch has online candidates before orders go READY.
        with ThreadPoolExecutor(max_workers=min(32, max(1, len(riders)))) as pool:
            list(pool.map(lambda rider: self.ping_once(rider, moving=False), riders))

        rider_threads = []
        for rider in riders:
            thread = threading.Thread(target=self.rider_loop, args=(rider, run_id),
                                      name=f"sim-rider-{rider.index}", daemon=True)
            thread.start()
            rider_threads.append(thread)

        deadline = time.monotonic() + args.timeout
        try:
            with ThreadPoolExecutor(max_workers=args.workers, thread_name_prefix="sim-order") as pool:
                futures = [
                    pool.submit(self.order_flow, customer["token"], restaurant_id, run_id, index)
                    for index in range(args.orders)
                ]
                # Order flow failures are recorded in metrics; wait for all submissions.
                for future in futures:
                    try:
                        future.result()
                    except Exception as exc:  # noqa: BLE001 - report and keep draining
                        self.metrics.error("order_flow", str(exc))

            last_report = 0.0
            while time.monotonic() < deadline:
                counts, _, _ = self.metrics.snapshot()
                if counts["delivered"] >= args.orders:
                    break
                now = time.monotonic()
                if now - last_report >= 2.0:
                    last_report = now
                    print(f"[sim] t={now - started_at:5.1f}s created={counts['orders_created']} "
                          f"ready={counts['ready']} accepted={counts['rider_accepted']} "
                          f"rejected={counts['rider_rejected']} delivered={counts['delivered']} "
                          f"errors={counts['errors']}", flush=True)
                time.sleep(0.25)
        finally:
            self.stop_event.set()
            for thread in rider_threads:
                thread.join(timeout=3.0)
            self.delivery_pool.shutdown(wait=False, cancel_futures=True)

        elapsed = time.monotonic() - started_at
        final_statuses, failed_orders = self.collect_final_statuses(customer["token"])
        counts, errors, _ = self.metrics.snapshot()

        print("\n[sim] ===== summary =====", flush=True)
        for key in sorted(counts):
            print(f"[sim] {key:>32}: {counts[key]}", flush=True)
        print(f"[sim] final order statuses        : {dict(final_statuses)}", flush=True)
        print(f"[sim] elapsed                     : {elapsed:.1f}s "
              f"({args.orders / max(elapsed, 0.001) * 60.0:.1f} orders/min)", flush=True)
        if errors:
            print(f"[sim] first errors:", flush=True)
            for line in errors[:10]:
                print(f"       - {line}", flush=True)

        success = counts["delivered"] >= args.orders and not failed_orders
        print(f"[sim] RESULT: {'PASS' if success else 'FAIL'}", flush=True)
        return 0 if success else 1

    def ping_once(self, rider: Rider, moving: bool, phase: float = 0.0) -> None:
        lat, lng = rider_position(rider, phase, moving)
        try:
            status, data = http_json(
                "POST",
                join_url(self.base_url, f"/api/riders/{rider.actor_id}/location"),
                {"lat": lat, "lng": lng},
                auth_headers(rider.token),
                timeout=15.0,
            )
            if status == 200:
                self.metrics.bump("location_pings")
            elif status == 409:
                self.metrics.bump("ping_inactive")
            else:
                self.metrics.error("rider_ping", f"rider={rider.index} HTTP {status} {error_summary(data)}")
        except Exception as exc:  # noqa: BLE001 - keep the simulation alive and record
            self.metrics.error("rider_ping", f"rider={rider.index} {exc}")

    def rider_loop(self, rider: Rider, run_id: str) -> None:
        args = self.args
        phase = random.random() * 2.0 * math.pi
        last_ping = time.monotonic()
        rejected_offer_ids: set[str] = set()

        while not self.stop_event.is_set():
            now = time.monotonic()
            if now - last_ping >= args.ping_interval:
                phase += 0.35
                self.ping_once(rider, moving=True, phase=phase)
                last_ping = now

            try:
                status, data = http_json(
                    "GET",
                    join_url(self.base_url, f"/api/riders/{rider.actor_id}/offers"),
                    headers=auth_headers(rider.token),
                    timeout=15.0,
                )
                if status != 200 or not isinstance(data, dict):
                    self.metrics.error("rider_offers", f"rider={rider.index} HTTP {status} {error_summary(data)}")
                else:
                    for offer in data.get("offers", []):
                        if self.stop_event.is_set():
                            break
                        offer_id = str(offer.get("offer_id"))
                        order_id = str(offer.get("order_id"))
                        if not offer_id or not order_id:
                            continue
                        # Human-like jitter spreads concurrent HTTP traffic.
                        time.sleep(random.uniform(0.01, 0.08))
                        reject = (
                            offer_id not in rejected_offer_ids
                            and random.random() < args.reject_rate
                        )
                        if reject:
                            rejected_offer_ids.add(offer_id)
                            reject_status, reject_data = http_json(
                                "POST",
                                join_url(self.base_url, f"/api/riders/{rider.actor_id}/offers/{offer_id}/reject"),
                                headers=auth_headers(rider.token),
                                timeout=15.0,
                            )
                            if reject_status == 200:
                                self.metrics.bump("rider_rejected")
                            elif reject_status == 409:
                                self.metrics.bump("reject_conflict")
                            else:
                                self.metrics.error("offer_reject",
                                                   f"rider={rider.index} HTTP {reject_status} {error_summary(reject_data)}")
                            continue

                        accept_status, accept_data = http_json(
                            "POST",
                            join_url(self.base_url, f"/api/riders/{rider.actor_id}/offers/{offer_id}/accept"),
                            headers=auth_headers(rider.token),
                            timeout=15.0,
                        )
                        if accept_status == 200 and isinstance(accept_data, dict):
                            self.metrics.bump("rider_accepted")
                            confirmed_order_id = str(accept_data.get("order_id") or order_id)
                            self.delivery_pool.submit(self.deliver_order, rider, confirmed_order_id)
                        elif accept_status == 409:
                            code = api_error_code(accept_data)
                            self.metrics.bump(f"accept_conflict_{code or 'UNKNOWN'}")
                        else:
                            self.metrics.error("offer_accept",
                                               f"rider={rider.index} HTTP {accept_status} {error_summary(accept_data)}")
            except Exception as exc:  # noqa: BLE001 - keep polling until stopped
                self.metrics.error("rider_loop", f"rider={rider.index} {exc}")
                time.sleep(0.25)

            self.stop_event.wait(args.poll_interval)

    def deliver_order(self, rider: Rider, order_id: str) -> None:
        try:
            time.sleep(random.uniform(0.10, 0.30))
            status, data = change_status(self.base_url, rider.token, order_id, "PICKED_UP")
            if status != 200:
                self.metrics.error("picked_up", f"rider={rider.index} order={order_id} "
                                                f"HTTP {status} {error_summary(data)}")
                return
            self.metrics.bump("picked_up")
            time.sleep(random.uniform(0.25, 0.65))
            status, data = change_status(self.base_url, rider.token, order_id, "DELIVERED")
            if status != 200:
                self.metrics.error("delivered", f"rider={rider.index} order={order_id} "
                                                f"HTTP {status} {error_summary(data)}")
                return
            self.metrics.bump("delivered")
        except Exception as exc:  # noqa: BLE001
            self.metrics.error("deliver_order", f"rider={rider.index} order={order_id} {exc}")

    def order_flow(self, customer_token: str, restaurant_id: str, run_id: str, index: int) -> None:
        args = self.args
        try:
            key = f"sim-{run_id}-{index:05d}"
            status, order = place_order(self.base_url, customer_token, restaurant_id, key)
            if status != 201 or not isinstance(order, dict):
                self.metrics.error("create_order", f"#{index} HTTP {status} {error_summary(order)}")
                return
            order_id = str(order["id"])
            self.metrics.add_order(order_id)
            self.metrics.bump("orders_created")

            event_id = f"evt-sim-{run_id}-{index:05d}"
            status, data = send_payment_webhook(self.base_url, order_id, event_id, args.webhook_secret)
            if status != 200:
                self.metrics.error("webhook", f"order={order_id} HTTP {status} {error_summary(data)}")
                return
            self.metrics.bump("paid")

            status, data = change_status(self.base_url, self.restaurant_token, order_id, "ACCEPTED")
            if status != 200:
                self.metrics.error("accepted", f"order={order_id} HTTP {status} {error_summary(data)}")
                return
            self.metrics.bump("restaurant_accepted")

            status, data = change_status(self.base_url, self.restaurant_token, order_id, "READY")
            if status != 200:
                self.metrics.error("ready", f"order={order_id} HTTP {status} {error_summary(data)}")
                return
            self.metrics.bump("ready")
        except Exception as exc:  # noqa: BLE001
            self.metrics.error("order_flow", f"#{index} {exc}")

    def collect_final_statuses(self, customer_token: str) -> Tuple[Counter[str], List[str]]:
        statuses: Counter[str] = Counter()
        failed: List[str] = []
        _, _, order_ids = self.metrics.snapshot()
        if not order_ids:
            return statuses, failed

        def fetch(order_id: str) -> Tuple[str, Optional[str]]:
            try:
                status, data = http_json(
                    "GET",
                    join_url(self.base_url, f"/api/orders/{order_id}"),
                    headers=auth_headers(customer_token),
                    timeout=15.0,
                )
                if status == 200 and isinstance(data, dict):
                    return str(data.get("status", "UNKNOWN")), None
                return "UNKNOWN", f"order={order_id} HTTP {status} {error_summary(data)}"
            except Exception as exc:  # noqa: BLE001
                return "UNKNOWN", f"order={order_id} {exc}"

        with ThreadPoolExecutor(max_workers=min(32, len(order_ids))) as pool:
            for order_status, failure in pool.map(fetch, order_ids):
                statuses[order_status] += 1
                if failure:
                    failed.append(failure)
        if statuses.get("DELIVERED", 0) < self.args.orders:
            failed.append(f"only {statuses.get('DELIVERED', 0)}/{self.args.orders} orders reached DELIVERED")
        return statuses, failed


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def parse_args(argv: Optional[List[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Tomato Live 200-order / 100-rider HTTP load simulator")
    parser.add_argument("--base-url", default=os.environ.get("TOMATO_BASE_URL", "http://localhost:8080"),
                        help="Backend base URL (default: http://localhost:8080)")
    parser.add_argument("--orders", type=int, default=200, help="Number of orders to place (default: 200)")
    parser.add_argument("--riders", type=int, default=100, help="Number of moving riders (default: 100)")
    parser.add_argument("--capacity", type=int, default=3, help="Active order capacity per rider (default: 3)")
    parser.add_argument("--reject-rate", type=float, default=0.10,
                        help="Probability that a rider rejects an offer to exercise re-offering (default: 0.10)")
    parser.add_argument("--timeout", type=float, default=180.0, help="Overall timeout in seconds (default: 180)")
    parser.add_argument("--workers", type=int, default=16, help="Concurrent order-flow workers (default: 16)")
    parser.add_argument("--poll-interval", type=float, default=0.5,
                        help="Seconds between rider offer inbox polls (default: 0.5)")
    parser.add_argument("--ping-interval", type=float, default=5.0,
                        help="Seconds between rider location pings (default: 5)")
    parser.add_argument("--webhook-secret", default=os.environ.get("PAYMENT_WEBHOOK_SECRET", "whsec_aiopen_r2_test"))
    parser.add_argument("--customer-email", default="customer@tomatolive.test")
    parser.add_argument("--restaurant-email", default="restaurant@tomatolive.test")
    parser.add_argument("--password", default=DEFAULT_PASSWORD)
    parser.add_argument("--no-eval-hooks", action="store_true",
                        help="Skip /api/eval/actors and register riders publicly")
    parser.add_argument("--seed", type=int, default=None, help="Optional RNG seed")
    args = parser.parse_args(argv)
    if args.orders < 1 or args.riders < 1:
        parser.error("--orders and --riders must be positive")
    if not 0.0 <= args.reject_rate < 1.0:
        parser.error("--reject-rate must be in [0, 1)")
    if args.capacity < 1:
        parser.error("--capacity must be at least 1")
    return args


def main(argv: Optional[List[str]] = None) -> int:
    args = parse_args(argv)
    if args.seed is not None:
        random.seed(args.seed)
    return Simulator(args).run()


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        print("\n[sim] interrupted", file=sys.stderr)
        sys.exit(130)
    except Exception as exc:  # noqa: BLE001 - CLI top-level error
        print(f"[sim] fatal: {exc}", file=sys.stderr)
        sys.exit(2)
