/**
 * Server-sent-events hub.
 *
 * The receive direction is one-way, so SSE replaces WebSocket entirely and the
 * server keeps zero runtime dependencies. A device may hold several streams
 * (reconnects that have not timed out yet), so subscribers are a set.
 */
export function createSseHub({ heartbeatMs }) {
  const subscribers = new Map(); // deviceId -> Set<ServerResponse>
  let heartbeat = null;

  function writeEvent(res, { id, event, data }) {
    if (res.writableEnded || res.destroyed) return false;
    if (id) res.write(`id: ${id}\n`);
    if (event) res.write(`event: ${event}\n`);
    res.write(`data: ${data}\n\n`);
    return true;
  }

  function open(deviceId, res) {
    res.writeHead(200, {
      'content-type': 'text/event-stream; charset=utf-8',
      'cache-control': 'no-store',
      connection: 'keep-alive',
      'x-accel-buffering': 'no',
    });
    res.write('retry: 3000\n\n');

    let set = subscribers.get(deviceId);
    if (!set) {
      set = new Set();
      subscribers.set(deviceId, set);
    }
    set.add(res);
    res.on('close', () => {
      set.delete(res);
      if (set.size === 0) subscribers.delete(deviceId);
    });
    return res;
  }

  /** Returns how many live streams accepted the message. */
  function publish(deviceId, message) {
    const set = subscribers.get(deviceId);
    if (!set || set.size === 0) return 0;
    const payload = JSON.stringify(message);
    let delivered = 0;
    for (const res of set) {
      if (writeEvent(res, { id: message.id, event: 'message', data: payload })) delivered += 1;
    }
    return delivered;
  }

  function closeAll() {
    for (const set of subscribers.values()) {
      for (const res of set) {
        try {
          res.end();
        } catch {
          /* stream already gone */
        }
      }
    }
    subscribers.clear();
  }

  function start() {
    if (heartbeat) return;
    heartbeat = setInterval(() => {
      for (const set of subscribers.values()) {
        for (const res of set) {
          if (!res.writableEnded) res.write(': keepalive\n\n');
        }
      }
    }, heartbeatMs);
    heartbeat.unref();
  }

  function stop() {
    if (heartbeat) clearInterval(heartbeat);
    heartbeat = null;
    closeAll();
  }

  return { open, publish, start, stop, closeAll, get subscribers() {
    let n = 0;
    for (const set of subscribers.values()) n += set.size;
    return n;
  } };
}
