# ==============================================================================
# Athena (Java) 后端多阶段构建 Dockerfile (athena-backend:latest)
# ==============================================================================
# 阶段 1：maven:3.9-eclipse-temurin-25 编译打包 Spring Boot Fat JAR
# 阶段 2：eclipse-temurin:25-jre 精简运行时（安装 python3 与 curl 供 Skill 执行与探活）
# ==============================================================================

FROM maven:3.9-eclipse-temurin-25 AS builder

WORKDIR /build

# 限制构建期 JVM 内存上限，避免在 Docker Desktop 低内存虚拟机中触发内核 OOM 终止
ENV MAVEN_OPTS="-Xmx1024m -XX:MaxMetaspaceSize=256m -XX:ReservedCodeCacheSize=96m"

# 优先拷贝 pom.xml 并预拉取 Maven 依赖，充分利用 Docker 层缓存
COPY pom.xml ./pom.xml
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q dependency:go-offline

# 拷贝后端源码与资源文件，编译打包可执行 JAR（跳过测试以加速镜像构建）
COPY src ./src
COPY config ./config
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q package -DskipTests && \
    cp target/athena-backend-*.jar /build/app.jar && \
    java -Djarmode=tools -jar /build/app.jar extract --layers --destination /build/extracted && \
    mkdir -p /build/extracted/dependencies /build/extracted/spring-boot-loader /build/extracted/snapshot-dependencies /build/extracted/application

# ------------------------------------------------------------------------------
# 阶段二：Java 25 JRE 运行时镜像
# ------------------------------------------------------------------------------
FROM eclipse-temurin:25-jre

WORKDIR /app

# 安装 python3（仅保留供本地测试 Mock MCP Server 使用；生产 Skill/任意脚本统一在隔离的 athena-sandbox-runtime 容器中执行）及 curl（供容器健康探活）
RUN --mount=type=cache,target=/var/cache/apt,sharing=locked \
    --mount=type=cache,target=/var/lib/apt,sharing=locked \
    set -eux; \
    rm -f /etc/apt/apt.conf.d/docker-clean; \
    apt-get update; \
    apt-get install -y --no-install-recommends \
        python3 \
        curl \
        ca-certificates

# 创建无登录权限的系统用户与组 athena，避免容器以 root 身份运行
RUN groupadd -r athena && useradd -r -g athena -d /app -s /sbin/nologin athena

# 拷贝编译产物 Fat JAR 与容器入口脚本，预建运行时可写目录并授权给非 root 用户 athena
COPY --from=builder /build/extracted/dependencies/ /app/
COPY --from=builder /build/extracted/spring-boot-loader/ /app/
COPY --from=builder /build/extracted/snapshot-dependencies/ /app/
COPY --from=builder /build/extracted/application/ /app/
COPY entrypoint.sh /app/entrypoint.sh
RUN mkdir -p /app/var /app/var/skill-executions /app/recruitment-state && chmod +x /app/entrypoint.sh && chown -R athena:athena /app

# 暴露 Spring Boot HTTP 服务端口
EXPOSE 8000

# 切换至非 root 运行用户（兼容 /tmp 临时目录与 /usr/bin/python3 子进程执行）
USER athena

ENTRYPOINT ["/app/entrypoint.sh"]
CMD ["api"]
