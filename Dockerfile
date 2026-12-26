FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
ARG SERVICE=gateway-service

COPY pom.xml ./
COPY blinkut-common/pom.xml ./blinkut-common/pom.xml
COPY inventory-service/pom.xml ./inventory-service/pom.xml
COPY catalog-service/pom.xml ./catalog-service/pom.xml
COPY checkout-service/pom.xml ./checkout-service/pom.xml
COPY notification-worker/pom.xml ./notification-worker/pom.xml
COPY mock-payment-service/pom.xml ./mock-payment-service/pom.xml
COPY ai-ops-service/pom.xml ./ai-ops-service/pom.xml
COPY gateway-service/pom.xml ./gateway-service/pom.xml

# Warm Maven dependency cache for only the target service + common module
RUN mvn -B -q -Dmaven.wagon.http.retryHandler.count=3 -pl ${SERVICE} -am dependency:go-offline || true

COPY blinkut-common ./blinkut-common
COPY inventory-service ./inventory-service
COPY catalog-service ./catalog-service
COPY checkout-service ./checkout-service
COPY notification-worker ./notification-worker
COPY mock-payment-service ./mock-payment-service
COPY ai-ops-service ./ai-ops-service
COPY gateway-service ./gateway-service
RUN mvn -B -q -DskipTests -Dmaven.wagon.http.retryHandler.count=3 -pl ${SERVICE} -am package

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
ARG SERVICE=gateway-service
COPY --from=build /app/${SERVICE}/target/${SERVICE}-1.0.0.jar /app/app.jar
COPY docs ./docs
COPY observability ./observability
EXPOSE 3000 3001 3002 3003 3004 3005 3006
ENTRYPOINT ["java", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=75.0", "-Djava.security.egd=file:/dev/./urandom", "-jar", "/app/app.jar"]
