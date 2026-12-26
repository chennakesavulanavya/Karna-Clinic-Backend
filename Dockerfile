# Build stage: use the exact Maven version already pinned by the project wrapper.
FROM maven:3.9.15-eclipse-temurin-17 AS build

WORKDIR /app

# Cache dependency resolution separately from application source changes.
COPY pom.xml .
RUN mvn -B -DskipTests dependency:go-offline

COPY src ./src
RUN mvn -B clean package -DskipTests

# Runtime stage: keep the existing Java 17 runtime behavior without build tools.
FROM eclipse-temurin:17-jre

WORKDIR /app

COPY --from=build /app/target/*.jar app.jar

EXPOSE 8080

# Preserve the existing production startup behavior.
ENTRYPOINT ["sh","-c","java -jar app.jar"]
