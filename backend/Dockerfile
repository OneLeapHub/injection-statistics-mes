# 沙箱/生产部署镜像：部署机内用 Maven 多阶段构建 jar（避免往仓库提交大体积二进制 jar）
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY .mvn .mvn
COPY pom.xml ./
RUN mvn -q -B -s .mvn/settings.xml -DskipTests dependency:go-offline
COPY src ./src
RUN mvn -q -B -s .mvn/settings.xml -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
ENV TZ=Asia/Shanghai JAVA_OPTS="-Xms512m -Xmx1024m"
COPY --from=build /app/target/injection-statistics-mes-1.0.0.jar app.jar
EXPOSE 8080
ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -jar app.jar"]