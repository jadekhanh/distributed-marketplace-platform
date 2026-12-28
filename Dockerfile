FROM eclipse-temurin:21-jdk AS build

ARG SERVICE_MODULE=order-service

WORKDIR /app

COPY pom.xml .
COPY shared-kafka-events ./shared-kafka-events
COPY shared-internal-auth ./shared-internal-auth
COPY order-service ./order-service
COPY inventory-service ./inventory-service
COPY payment-service ./payment-service
COPY auth-service ./auth-service
COPY catalog-service ./catalog-service
COPY cart-service ./cart-service
COPY seller-service ./seller-service
COPY notification-service ./notification-service
COPY review-service ./review-service

RUN apt-get update && apt-get install -y maven && rm -rf /var/lib/apt/lists/*
RUN mvn clean package -DskipTests -pl ${SERVICE_MODULE} -am

FROM eclipse-temurin:21-jre

ARG SERVICE_MODULE=order-service

WORKDIR /app

COPY --from=build /app/${SERVICE_MODULE}/target/*-exec.jar app.jar

EXPOSE 8080

ENTRYPOINT ["java", "-jar", "app.jar"]
