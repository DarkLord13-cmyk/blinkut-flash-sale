FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml ./
COPY blinkut-common ./blinkut-common
COPY inventory-service ./inventory-service
COPY catalog-service ./catalog-service
COPY checkout-service ./checkout-service
COPY notification-worker ./notification-worker
COPY mock-payment-service ./mock-payment-service
COPY ai-ops-service ./ai-ops-service
COPY gateway-service ./gateway-service
RUN mvn -q -DskipTests package

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
ARG SERVICE=gateway-service
COPY --from=build /app/${SERVICE}/target/${SERVICE}-1.0.0.jar /app/app.jar
COPY docs ./docs
COPY observability ./observability
EXPOSE 3000 3001 3002 3003 3004 3005 3006
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
