// Monotonic time protects an active authorization lease even when the wall
// clock changes or the next broker request is stalled.
export const pairLeaseMilliseconds = 45000;

export function pairTransportAuthorized({ ready, approved, checkedAt }, now = performance.now()) {
  return ready && (!approved || now - checkedAt < pairLeaseMilliseconds);
}

export function reconnectDelay(failures) {
  return Math.min(300000, 15000 * 2 ** Math.max(0, Math.min(failures, 6) - 1));
}

export function roomPollInterval(failures) {
  return failures >= 2 ? 15000 : 5000;
}
