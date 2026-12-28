FROM node:24-bookworm-slim AS ui
WORKDIR /work/frontend
COPY frontend/package.json frontend/pnpm-lock.yaml ./
RUN corepack pnpm install --frozen-lockfile --ignore-scripts
COPY frontend/ ./
RUN corepack pnpm run build

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /work/backend
COPY backend/pom.xml ./
COPY backend/src ./src
COPY --from=ui /work/frontend/dist /work/frontend/dist
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -Pspa -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre-jammy
WORKDIR /app
COPY scripts/certs/russian-trusted-root.crt /app/
RUN keytool -importcert -noprompt -alias gigachat-trusted-ca -file russian-trusted-root.crt -cacerts -storepass changeit
COPY --from=build /work/backend/target/spa/*.jar /app/tripmind.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/tripmind.jar"]
