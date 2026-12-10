# 多阶段构建：构建阶段带 Maven 与 JDK，运行阶段只有 JRE。
# 最终镜像不含源码、不含 Maven、不含 JDK。

FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build

# 先只拷 pom 拉依赖，源码改动不会让这一层失效
COPY pom.xml .
RUN mvn -B -q -DskipTests dependency:go-offline

COPY src ./src
RUN mvn -B -q -DskipTests package

# 运行阶段。alpine 变体：266 MB，对应 Ubuntu 变体的 433 MB。
# 省下的 167 MB 不是靠删功能，是换了更小的基础镜像；代价是 sh 变成 busybox ash，
# 健康检查因此不能再用 bash 的 /dev/tcp（见文件末尾）。
FROM eclipse-temurin:17-jre-alpine

# 非 root 运行：容器内的进程不需要写权限，也不该有
RUN addgroup -S -g 1001 app \
    && adduser -S -u 1001 -G app app

WORKDIR /app
COPY --from=build --chown=app:app /build/target/*.jar /app/app.jar

# logback-spring.xml 写的是相对路径 logs/，工作目录是 /app，所以要先把目录建出来并交给 app。
# 不建的话启动直接失败：Failed to create parent directories for [/app/logs/escrow-platform.log]
RUN mkdir -p /app/logs && chown -R app:app /app

USER app
EXPOSE 8080

# 堆参数与 profile 走环境变量，不在镜像里写死
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75"
ENV SPRING_PROFILES_ACTIVE="prod"

# 用 exec 形式转发信号，容器停止时 JVM 能收到 SIGTERM 做优雅关闭
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]

# 就绪判据走 /actuator/health，不走 /actuator/health/readiness——后者不在
# SecurityConfig 的放行列表里，容器内请求会拿到 401（docs/decisions.md #3 只放行
# /actuator/health）。
# 用 busybox 的 wget 而不是 /dev/tcp：alpine 的 sh 是 busybox ash，没有 /dev/tcp，
# 装 bash 只为这一个探针不划算。
HEALTHCHECK --interval=15s --timeout=5s --start-period=60s --retries=5 \
    CMD wget -q -O - http://127.0.0.1:8080/actuator/health | grep -q '"status":"UP"'
