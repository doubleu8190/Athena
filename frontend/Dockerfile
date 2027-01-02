# ==============================================================================
# Athena Frontend 多阶段构建 Dockerfile
# 阶段 1：使用 Node.js 22 构建生产静态产物
# 阶段 2：使用 Nginx 托管 SPA 并通过 envsubst 注入后端上游地址
# ==============================================================================

FROM node:22-alpine AS builder
WORKDIR /app

# 先拷贝依赖清单以充分利用 Docker 构建缓存
COPY package*.json ./
RUN --mount=type=cache,target=/root/.npm npm ci

# 拷贝源码并执行类型检查与 Vite 生产构建
COPY . ./
RUN npm run build

FROM nginx:alpine

# 拷贝前端静态构建产物
COPY --from=builder /app/dist /usr/share/nginx/html

# 拷贝 Nginx 模板（nginx:alpine 启动时自动使用 envsubst 渲染至 /etc/nginx/conf.d/default.conf）
COPY docker/nginx.conf.template /etc/nginx/templates/default.conf.template

# 仅允许 envsubst 替换 ATHENA_ 前缀变量，避免误清空 $uri、$http_host、$http_origin 等 Nginx 内置变量
ENV NGINX_ENVSUBST_FILTER=^ATHENA_
ENV ATHENA_BACKEND_UPSTREAM=host.docker.internal:8000

EXPOSE 80
CMD ["nginx", "-g", "daemon off;"]
