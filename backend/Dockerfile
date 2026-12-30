# 沙箱/生产部署镜像：直接打包仓库内已构建好的可执行 jar（backend/app.jar），
# 不在部署机上做 Maven 构建，避免小规格 ECS 上依赖下载/编译超时及额外基础镜像拉取失败。
FROM eclipse-temurin:21-jre
WORKDIR /app
ENV TZ=Asia/Shanghai JAVA_OPTS="-Xms512m -Xmx1024m"
COPY app.jar /app/app.jar
EXPOSE 8080
ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -jar app.jar"]