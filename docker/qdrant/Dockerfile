FROM busybox:1.37.0-musl@sha256:f6a95d611e0a8780fabdb2aec43e31275b2720dfefa3e41b16835bfc42454478 AS healthcheck
FROM qdrant/qdrant:v1.20.3

COPY --from=healthcheck /bin/busybox /usr/local/bin/busybox
