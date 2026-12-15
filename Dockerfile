FROM eclipse-temurin:21-jdk-alpine AS builder
WORKDIR /build
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY src/main src/main
RUN chmod +x mvnw && ./mvnw -B -ntp -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S ledger && adduser -S -G ledger ledger
WORKDIR /app
COPY --from=builder /build/target/finledger-*.jar app.jar
USER ledger
ENV SPRING_PROFILES_ACTIVE=container
HEALTHCHECK --interval=10s --timeout=8s --start-period=60s --retries=3 \
  CMD wget -q -T 7 -O /dev/null http://127.0.0.1:8080/actuator/health || exit 1
ENTRYPOINT ["java", "-jar", "app.jar"]
