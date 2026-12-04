# ==============================================================================
# Athena 沙盒编排网关镜像 (athena-sandbox-gateway:latest)
# ==============================================================================
FROM golang:1.24-alpine AS builder

WORKDIR /src
COPY go.mod ./
COPY *.go ./

RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/sandbox-gateway .

FROM alpine:3.21

COPY --from=builder /out/sandbox-gateway /usr/local/bin/sandbox-gateway

EXPOSE 8090

HEALTHCHECK --interval=10s --timeout=5s --retries=3 --start-period=5s \
    CMD ["/usr/local/bin/sandbox-gateway", "-healthcheck"]

ENTRYPOINT ["/usr/local/bin/sandbox-gateway"]
