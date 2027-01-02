FROM clickhouse/clickhouse-server:24.8-alpine

COPY entrypoint.sh /usr/local/bin/athena-clickhouse-entrypoint
RUN chmod +x /usr/local/bin/athena-clickhouse-entrypoint
ENTRYPOINT ["/usr/local/bin/athena-clickhouse-entrypoint"]
