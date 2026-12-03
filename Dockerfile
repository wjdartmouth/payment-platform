FROM maven:3.10.2-eclipse-temurin-25 AS build
WORKDIR /workspace

COPY pom.xml .
RUN mvn --batch-mode --no-transfer-progress -DskipTests dependency:go-offline

COPY src ./src
RUN mvn --batch-mode --no-transfer-progress -DskipTests package

FROM eclipse-temurin:25-jre AS runtime
WORKDIR /app

RUN useradd --system --uid 10001 appuser
COPY --from=build --chown=appuser:appuser /workspace/target/payment-platform.jar /app/payment-platform.jar

USER appuser
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/payment-platform.jar"]
