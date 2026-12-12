"""Per-user token buckets owned by the single Telegram polling loop."""
from collections import OrderedDict
from dataclasses import dataclass
import time

SECOND = 1_000_000_000


@dataclass(frozen=True)
class Rejection:
    retry_seconds: int
    warn: bool


class TokenBuckets:
    def __init__(self, capacity=10, refill_seconds=1, clock=time.monotonic_ns):
        if capacity < 1 or refill_seconds < 1:
            raise ValueError("Token capacity and refill interval must be positive integers")
        # A token costs one refill interval. Integer credit preserves partial refills.
        self.cost = refill_seconds * SECOND
        self.maximum = capacity * self.cost
        self.clock = clock
        self.users = OrderedDict()

    @classmethod
    def from_env(cls, env):
        return cls(int(env.get("GATEWAY_BURST", "10")), int(env.get("GATEWAY_REFILL_SECONDS", "1")))

    def expire(self):
        cutoff = self.clock() - self.maximum
        while self.users:
            oldest = next(iter(self.users.values()))
            if oldest[0] > cutoff:
                break
            self.users.popitem(last=False)

    def take(self, user_id: int) -> Rejection | None:
        self.expire()
        now = self.clock()
        last, credit, warned = self.users.pop(user_id, (now, self.maximum, False))
        credit = min(self.maximum, credit + now - last)
        if credit >= self.cost:
            self.users[user_id] = (now, credit - self.cost, False)
            return None
        self.users[user_id] = (now, credit, True)
        wait = (self.cost - credit + SECOND - 1) // SECOND
        return Rejection(wait, not warned)
