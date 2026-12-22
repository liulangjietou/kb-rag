# 构建阶段。Node 版本与 CI 一致。
FROM node:22-alpine AS build

WORKDIR /build

COPY package.json package-lock.json ./
RUN npm ci

COPY . .
RUN npm run build

# 运行阶段。非 root 的 nginx，监听 8080。
FROM nginxinc/nginx-unprivileged:1.28-alpine

# 启动时由官方入口脚本用环境变量渲染；只替换 KB_ 开头的变量，nginx 自己的 $uri 等不受影响。
ENV KB_SERVER_ORIGIN=http://kb-rag-server:20000 \
    NGINX_ENVSUBST_FILTER=^KB_
COPY nginx.conf.template /etc/nginx/templates/default.conf.template
COPY --from=build /build/dist /usr/share/nginx/html

EXPOSE 8080
