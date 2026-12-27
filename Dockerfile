FROM node:22-slim AS web-build
RUN corepack enable && corepack prepare pnpm@12.21.0 --activate
WORKDIR /web
COPY web/package.json web/pnpm-lock.yaml web/pnpm-workspace.yaml ./
RUN pnpm install --frozen-lockfile
COPY web/ ./
RUN pnpm build

FROM maven:3.9.11-eclipse-temurin-17 AS build
# NativeRunsTest exercises the real Python report subprocess during verify.
RUN apt-get update && apt-get install -y --no-install-recommends python3 \
 && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY pom.xml .
COPY src ./src
COPY docs/contracts/product-v1 ./docs/contracts/product-v1
COPY docs/contracts/product-v1-rc.3 ./docs/contracts/product-v1-rc.3
COPY --from=web-build /web/dist ./web/dist
# Tests already run in the CI "mvn verify" step (shared exclusions in scripts/offline-excludes.txt); re-running them
# inside the constrained image build only added flakiness, so the image build packages without them.
RUN mvn -B verify -DskipTests dependency:copy-dependencies -DincludeScope=runtime -DoutputDirectory=/app/lib \
 && mkdir -p /app/classes && cp -R target/classes/. /app/classes/

FROM eclipse-temurin:17-jre
# The optional single-device console prepares a loopback H.264/PS source at startup.
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg \
 && rm -rf /var/lib/apt/lists/*
COPY --from=build /app /app
USER 10001:10001
WORKDIR /run/simulator
ENV DS_STATE_DIR=/run/simulator DS_HTTP_PORT=18090
ENTRYPOINT ["java","-XX:MaxRAMPercentage=60.0","-cp","/app/classes:/app/lib/*"]
CMD ["io.github.lunasaw.devicesimulator.web.Main"]
