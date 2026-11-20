# Supply a deployment-reviewed digest, for example node:24-bookworm-slim@sha256:...
ARG NODE_IMAGE
FROM ${NODE_IMAGE}
WORKDIR /opt/pi
COPY package.json package-lock.json ./
RUN npm ci --ignore-scripts --no-audit --no-fund \
    && npm cache clean --force \
    && test "$(node node_modules/@earendil-works/pi-coding-agent/dist/bundle/cli.js --version)" = "1.5.2"
COPY container/diagnostic-output.mjs container/peer-status.mjs container/peer-status.test.mjs container/socket-relay.mjs container/socket-relay.test.mjs container/container-entry.mjs container/container-entry.test.mjs ./relay/
RUN node --test relay/peer-status.test.mjs relay/socket-relay.test.mjs relay/container-entry.test.mjs && rm relay/*.test.mjs
ENV HOME=/tmp/home \
    PI_CODING_AGENT_DIR=/tmp/home/agent \
    PI_OFFLINE=1
USER 10001:10001
WORKDIR /tmp
ENTRYPOINT ["node", "/opt/pi/node_modules/@earendil-works/pi-coding-agent/dist/bundle/cli.js"]
CMD ["--version"]
