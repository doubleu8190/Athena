# PostgreSQL 18 官方镜像（Bookworm 基底，保持与现有数据卷 glibc collation 兼容）。
FROM postgres:18-bookworm

COPY init/10-create-databases.sh /docker-entrypoint-initdb.d/10-create-databases.sh
COPY healthcheck.sh /usr/local/bin/athena-postgres-healthcheck
RUN chmod +x /usr/local/bin/athena-postgres-healthcheck
