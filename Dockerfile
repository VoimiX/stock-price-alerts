FROM node:24-alpine AS dashboard
WORKDIR /app/dashboard
COPY dashboard/package*.json ./
RUN npm ci --no-fund --no-audit
COPY dashboard/ ./
RUN npm run build

FROM gradle:8.13-jdk21 AS build
WORKDIR /app
COPY . .
COPY --from=dashboard /app/src/main/resources/admin src/main/resources/admin
RUN --mount=type=cache,target=/home/gradle/.gradle gradle --no-daemon installDist

FROM eclipse-temurin:21-jre
COPY --from=build /app/build/install/TickerPing /opt/tickerping
ENTRYPOINT ["/opt/tickerping/bin/TickerPing"]
