FROM python:3.12-slim
RUN apt-get update && apt-get install -y --no-install-recommends git ca-certificates     && rm -rf /var/lib/apt/lists/*     && groupadd --gid 10001 executor && useradd --uid 10001 --gid 10001 --create-home executor     && mkdir -p /data && chown executor:executor /data
WORKDIR /app
COPY --chown=executor:executor examples/repo-triage/*.py examples/repo-triage/*.json /app/
COPY --chown=executor:executor examples/repo-triage/web/ /app/web/
COPY --chown=executor:executor sdk/python/stream_agent/ /opt/stream-agent-sdk/stream_agent/
ENV PYTHONPATH=/opt/stream-agent-sdk
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
USER 10001:10001
STOPSIGNAL SIGTERM
ENTRYPOINT ["python3", "/app/run_executor.py"]
