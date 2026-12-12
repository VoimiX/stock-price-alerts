"""Circuit breaker for one synchronous gateway polling loop."""
import math
import time


class CircuitBreaker:
    THRESHOLD = 3
    DELAYS = (5, 10, 20, 30)

    def __init__(self, clock=time.monotonic):
        self.clock = clock
        self.success()

    def success(self):
        self.failures = 0
        self.next_probe = None

    def failure(self):
        self.failures += 1
        if self.failures >= self.THRESHOLD:
            step = min(self.failures - self.THRESHOLD, len(self.DELAYS) - 1)
            self.next_probe = self.clock() + self.DELAYS[step]

    @property
    def open(self):
        return self.next_probe is not None

    @property
    def due(self):
        return self.open and self.clock() >= self.next_probe

    def poll_timeout(self, normal):
        if self.open:
            return max(1, math.ceil(self.next_probe - self.clock()))
        return self.DELAYS[0] if self.failures else normal
