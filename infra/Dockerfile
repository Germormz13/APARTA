FROM node:24-bookworm-slim AS ui
WORKDIR /build/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./
RUN npm run build

FROM maven:3.9.11-eclipse-temurin-21 AS api
WORKDIR /build
COPY backend/ backend/
COPY --from=ui /build/frontend/dist frontend/dist/
RUN mvn -B -ntp -f backend/pom.xml -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=api /build/backend/target/aparta-0.1.0-SNAPSHOT.jar /app/aparta.jar
USER 10001:10001
ENV APP_BIND_ADDRESS=0.0.0.0
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/aparta.jar"]
