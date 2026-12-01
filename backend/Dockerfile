# syntax=docker/dockerfile:1
# 빌드 컨텍스트는 저장소 루트 (docker-compose.yml: context ., dockerfile backend/Dockerfile)

# 1) 화면 (Vue) 빌드
FROM node:22.16.0-bookworm-slim AS web
WORKDIR /web
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./
RUN npm run build

# 2) 백엔드 빌드. 화면 결과물을 static 리소스로 넣어 같은 출처에서 제공한다 (CSP default-src 'self')
FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /src
COPY backend/pom.xml .
RUN mvn -q -B dependency:go-offline
COPY backend/src ./src
COPY --from=web /web/dist ./src/main/resources/static
RUN mvn -q -B package -DskipTests

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 app
WORKDIR /app
COPY --from=build /src/target/trading-backend-*.jar /app/app.jar
USER app
# 2 vCPU / 4GB 서버: JVM 힙은 컨테이너 메모리의 50% 이내
ENV JAVA_OPTS="-XX:MaxRAMPercentage=50 -XX:+UseSerialGC"
EXPOSE 8080
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
