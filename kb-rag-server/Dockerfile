# 构建阶段。Maven 仓库放在 BuildKit 缓存里，改代码后重新构建不必再下载依赖。
FROM maven:3.9-eclipse-temurin-17 AS build

WORKDIR /build

COPY . .
# 测试由 CI 执行，不放进镜像构建。
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -DskipTests package

# 运行阶段，只保留 JRE。
FROM eclipse-temurin:17-jre

WORKDIR /app

COPY --from=build /build/kb-api/target/kb-rag-server.jar app.jar

RUN useradd --system --create-home --uid 10001 kbrag
USER kbrag

# 镜像不带 Chromium。关掉渲染后，要求 JS 渲染的网页来源退回静态抓取，而不是逐个失败。
ENV WEB_IMPORT_RENDER_ENABLED=false

# 20000 为业务端口；管理端口 20003 默认只监听容器内的 127.0.0.1，见 kb-rag-deploy/docs/ACTUATOR-SECURITY.md。
EXPOSE 20000

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
