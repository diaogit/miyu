# syntax=docker/dockerfile:1

# Zero runtime dependencies: the relay only uses Node built-ins, so there is no
# `npm install` step and no node_modules in the image.
FROM node:22-alpine

ENV NODE_ENV=production \
    NODE_OPTIONS=--disable-warning=ExperimentalWarning \
    PORT=9999 \
    HOST=0.0.0.0 \
    DB_PATH=/app/data/relay.db \
    BLOB_DIR=/app/data/blobs

WORKDIR /app

# No `apk add` here on purpose: on a NAS behind a flaky uplink the Alpine
# package index often cannot be fetched ("su-exec (no such package)"), which
# aborts the whole build. The entrypoint below only needs busybox tools that
# are already in the base image.

COPY package.json ./
COPY src ./src
COPY docker-entrypoint.sh /usr/local/bin/docker-entrypoint.sh

# Strip CRLF in case the file was edited on Windows; a `\r` in the shebang
# makes the kernel look for an interpreter called "/bin/sh\r".
RUN sed -i 's/\r$//' /usr/local/bin/docker-entrypoint.sh \
 && chmod +x /usr/local/bin/docker-entrypoint.sh \
 && mkdir -p /app/data \
 && chown -R node:node /app

EXPOSE 9999
VOLUME ["/app/data"]

HEALTHCHECK --interval=30s --timeout=3s --start-period=5s --retries=3 \
  CMD node -e "fetch('http://127.0.0.1:'+(process.env.PORT||9999)+'/healthz').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))"

STOPSIGNAL SIGTERM

ENTRYPOINT ["/usr/local/bin/docker-entrypoint.sh"]
CMD ["node", "src/index.js"]
