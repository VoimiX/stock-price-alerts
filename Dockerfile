FROM gradle:8.13-jdk21 AS build
WORKDIR /app
COPY . .
RUN --mount=type=cache,target=/home/gradle/.gradle gradle --no-daemon installDist

FROM eclipse-temurin:21-jre
COPY --from=build /app/build/install/TickerPing /opt/tickerping
ENTRYPOINT ["/opt/tickerping/bin/TickerPing"]
