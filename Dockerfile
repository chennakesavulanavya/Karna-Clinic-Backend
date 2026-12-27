# Multi-stage Docker build (eliminates runtime Maven Wrapper download from Maven Central)
# Build stage uses exact official Maven 3.9.15 + Eclipse Temurin 17 matching .mvn/wrapper/maven-wrapper.properties.
FROM maven:3.9.15-eclipse-temurin-17 AS build

WORKDIR /app

# Copy POM first so Maven dependencies are cached independently of application source changes.
COPY pom.xml ./
RUN mvn -B -DskipTests dependency:go-offline

COPY src ./src
RUN mvn -B clean package -DskipTests

# Lean runtime stage containing only Java 17 JRE and the packaged Spring Boot executable JAR.
FROM eclipse-temurin:17-jre

WORKDIR /app

COPY --from=build /app/target/*.jar app.jar

EXPOSE 8080

# Production container defaults to active profile "prod" and strict startup secret validation
# so missing, weak, or reused cryptographic keys fail startup cleanly (P26BR-HIGH-01).
# Use exec so java becomes PID 1 and receives SIGTERM directly for graceful shutdown (Phase 2.7.4).
# Tune JVM memory for Render Free (512 MB RAM, 0.1 CPU): default MaxRAMPercentage=25% leaves
# only ~128 MB heap, which causes OutOfMemoryError during Hibernate/Spring startup.
ENTRYPOINT ["sh","-c","exec java -XX:+UseSerialGC -Xms64m -XX:MaxRAMPercentage=65.0 -XX:MaxMetaspaceSize=128m -Dspring.profiles.active=${SPRING_PROFILES_ACTIVE:-prod} -Dtoken.secrets.strict-validation=${TOKEN_SECRETS_STRICT_VALIDATION:-true} -jar /app/app.jar"]
