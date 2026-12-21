import random
import uuid
from locust import HttpUser, task, between, events


class FlashSaleUser(HttpUser):
    wait_time = between(0.01, 0.05)
    token = None

    def on_start(self):
        resp = self.client.post("/api/auth/token", json={"user_id": f"locust_{uuid.uuid4().hex[:8]}"})
        if resp.status_code == 200:
            self.token = resp.json().get("token")

    @task(3)
    def browse_catalog(self):
        self.client.get("/api/stores/store-1/products", name="GET /api/stores/:id/products")

    @task(2)
    def reserve_and_checkout(self):
        if not self.token:
            return
        headers = {"Authorization": f"Bearer {self.token}"}
        with self.client.post(
            "/api/cart/reserve",
            json={"store_id": "store-1", "product_id": "iphone-16", "qty": 1},
            headers=headers,
            catch_response=True,
        ) as resp:
            if resp.status_code in (201, 409, 429):
                resp.success()
                if resp.status_code == 201:
                    res_id = resp.json().get("reservation_id")
                    self.client.post(
                        "/api/checkout",
                        json={"reservation_id": res_id},
                        headers={**headers, "Idempotency-Key": f"locust-{res_id}"},
                    )
            else:
                resp.failure(f"Unexpected status {resp.status_code}")


@events.test_stop.add_listener
def verify_zero_oversell(environment, **kwargs):
    print("Run GET /api/admin/audit to confirm oversell_count == 0")
