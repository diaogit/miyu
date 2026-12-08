# Deploying the relay

The relay is a single Node process with no npm dependencies and no database
server — anything that can run Node 22 can host it. Pick one of the paths below.

| Path | Good for | TLS | Notes |
|---|---|---|---|
| [Docker Compose](#docker-compose) | NAS, homelab, anything with Docker | yours to add | simplest, one command |
| [VPS + systemd + Caddy](#vps-with-systemd) | a public VPS with a domain | Caddy does it automatically | no Docker needed |
| [VPS + systemd + nginx](#nginx-instead-of-caddy) | existing nginx setups | certbot / acme.sh | |
| [Behind Cloudflare Tunnel](#behind-cloudflare-tunnel) | CGNAT, no port forwarding | Cloudflare | no inbound ports opened |

Whatever you choose, the relay speaks **plain HTTP on port 9999** and must be
reached only through a TLS terminator.

Attachment uploads stream to disk, so the relay's memory is not the ceiling; only
disk space, the proxy in front (Cloudflare: 100 MB per request; Caddy/nginx: your
`client_max_body_size`), and the client's own build-time cap.

---

## Requirements

- **Node.js >= 22.13** (`node:sqlite` is built in; there is no `npm install`)
- ~50 MB RAM at idle; disk grows with unacked attachments only
- A hostname and a TLS certificate, obtained however you like

---

## Docker Compose

```bash
git clone https://github.com/<you>/miyu.git
cd miyu/server

cp .env.example .env        # edit PORT / TTLs if you want
sudo docker compose up -d --build
curl -s localhost:9999/healthz
```

`docker-compose.yml` publishes `127.0.0.1:9999` on purpose: put a TLS terminator
in front of it. The image runs as `node` (uid 1000) and the entrypoint fixes
ownership of the mounted `./data` itself, so no manual `chown`.

To restart after a reboot, change `restart: "no"` to `restart: unless-stopped`
in `docker-compose.yml` once you are happy with the setup.

---

## VPS with systemd

Tested shape: Debian/Ubuntu, Node 22 from NodeSource or nvm, Caddy in front.

```bash
# 1. Node 22
curl -fsSL https://deb.nodesource.com/setup_22.x | sudo -E bash -
sudo apt-get install -y nodejs

# 2. a dedicated user and directory
sudo useradd --system --home /opt/miyu --shell /usr/sbin/nologin miyu
sudo mkdir -p /opt/miyu
sudo chown -R miyu:miyu /opt/miyu

# 3. the code
sudo -u miyu git clone https://github.com/<you>/miyu.git /opt/miyu
cd /opt/miyu/server
sudo -u miyu cp .env.example .env

# 4. the service
sudo cp /opt/miyu/deploy/vps/miyu-relay.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now miyu-relay
curl -s localhost:9999/healthz          # {"ok":true,...}
journalctl -u miyu-relay -n 20          # logs are JSON lines
```

`data/` is created next to `src/` and is owned by `miyu`; the unit already grants
write access to that one path and nothing else.

### TLS in front

```bash
sudo apt-get install -y caddy
sudo cp /opt/miyu/deploy/vps/Caddyfile /etc/caddy/Caddyfile
sudo sed -i 's/chat\.example\.com/your.domain/' /etc/caddy/Caddyfile
sudo systemctl reload caddy
```

Caddy fetches a certificate on first request. Two details in that Caddyfile are
load-bearing and worth keeping if you write your own:

- `flush_interval -1` on `/v1/messages`, otherwise SSE is buffered and messages
  arrive in bursts;
- `read_timeout 15m` / `write_timeout 15m`, otherwise a large attachment over a slow
  uplink is cut in the middle. If you raise `ATTACHMENT_MAX_BYTES`, raise these too.

### nginx instead of Caddy

`deploy/vps/nginx.conf` is a ready-to-edit example: it separates the SSE route
(`proxy_buffering off`, `gzip off`, one hour read timeout) from the normal
routes, and raises `client_max_body_size` to 96m. Certificates come from
certbot/acme.sh.

> With nginx in front, set `TRUST_PROXY=1` in `.env` so rate limiting sees real
> client addresses (nginx overwrites `X-Forwarded-For` in the example above).

---

## Behind Cloudflare Tunnel

Use this on a NAS or any host without a public IP. The relay keeps listening on
`127.0.0.1:9999` and `cloudflared` connects out.

```yaml
# ~/.cloudflared/config.yml
tunnel: <tunnel-id>
credentials-file: /etc/cloudflared/<tunnel-id>.json
ingress:
  - hostname: chat.example.com
    service: http://127.0.0.1:9999
  - service: http_status:404
```

Three things that bite here:

- Keep `TRUST_PROXY=0`. cloudflared connects from loopback, and honouring a
  client-supplied `X-Forwarded-For` would let anyone spoof their rate-limit
  bucket.
- `SSE_HEARTBEAT_MS` must stay under Cloudflare's 100 s idle timeout. The
  default of 60 s is fine; do not raise it.
- Cloudflare caps a single proxied upload at 100 MB on Free/Pro, which is why the
  client defaults to a 60 MiB ceiling. That ceiling only exists with Cloudflare in
  front: on a VPS with a direct TLS terminator you can raise
  `ATTACHMENT_MAX_BYTES` in `.env` and rebuild the client with
  `-PmaxUploadMb=<n>`. See "About that 60 MB attachment limit" in the root README.

---

## Verifying a deployment

```bash
curl -s https://your.domain/healthz                  # {"ok":true,...}
curl -sN -H 'Accept: text/event-stream' \
     -H "Authorization: Bearer <token>" \
     https://your.domain/v1/messages                 # stays open, sends ": keepalive"
```

The second command needs a token, which you get by registering a device — see the
API section of [`../server/README.md`](../server/README.md). If the stream closes
after ~100 s, an intermediate proxy is buffering; fix that before blaming the app.

## Backups

Only `server/data/` matters (SQLite file + attachment blobs). It contains
ciphertext and public keys only, but back it up as opaque data anyway:

```bash
sudo systemctl stop miyu-relay
sudo tar czf miyu-$(date +%F).tgz -C /opt/miyu/server data
sudo systemctl start miyu-relay
```
