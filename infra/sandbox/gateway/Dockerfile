# ==============================================================================
# Athena 沙盒编排网关镜像 (athena-sandbox-gateway:latest)
# ==============================================================================
FROM golang:1.24-alpine AS builder

WORKDIR /src
COPY go.mod ./
COPY *.go ./

RUN --mount=type=cache,target=/go/pkg/mod \
    --mount=type=cache,target=/root/.cache/go-build \
    CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/sandbox-gateway .

FROM alpine:3.21

COPY --from=builder /out/sandbox-gateway /usr/local/bin/sandbox-gateway

EXPOSE 8090

HEALTHCHECK --interval=3s --timeout=5s --retries=5 --start-period=3s \
    CMD ["/usr/local/bin/sandbox-gateway", "-healthcheck"]

ENTRYPOINT ["/usr/local/bin/sandbox-gateway"]
