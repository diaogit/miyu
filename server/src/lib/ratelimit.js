/**
 * In-memory sliding-window rate limiter.
 *
 * Keys are opaque strings (device id, or a salted IP digest) so no address is
 * ever held in memory or written anywhere.
 */
export function createRateLimiter({ limit, windowMs }) {
  const hits = new Map(); // key -> array of timestamps (ascending)

  function prune(arr, now) {
    const cutoff = now - windowMs;
    let i = 0;
    while (i < arr.length && arr[i] <= cutoff) i += 1;
    if (i > 0) arr.splice(0, i);
    return arr;
  }

  return {
    /** Returns true when the call is allowed. */
    take(key) {
      const now = Date.now();
      let arr = hits.get(key);
      if (!arr) {
        arr = [];
        hits.set(key, arr);
      }
      prune(arr, now);
      if (arr.length >= limit) return false;
      arr.push(now);
      return true;
    },
    /** Drops empty buckets so the map cannot grow without bound. */
    sweep() {
      const cutoff = Date.now() - windowMs;
      for (const [key, arr] of hits) {
        prune(arr, cutoff);
        if (arr.length === 0) hits.delete(key);
      }
    },
    get size() {
      return hits.size;
    },
  };
}
