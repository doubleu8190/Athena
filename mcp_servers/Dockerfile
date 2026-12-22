FROM python:3.12-slim

WORKDIR /app

ENV PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PYTHONPATH=/app

COPY . /app/mcp_servers

RUN groupadd -r mcp && useradd -r -g mcp -d /app -s /sbin/nologin mcp \
    && mkdir -p /data \
    && chown -R mcp:mcp /app /data

EXPOSE 8080

USER mcp

ENTRYPOINT ["python3", "-m"]
