# One image for the hosted demo: Spring Boot serves the API and the built React UI from the same
# origin, so no CORS setup or second service is needed. Local development does not use this file.

FROM node:22-alpine AS ui
WORKDIR /ui
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY backend/pom.xml ./
COPY backend/src/main ./src/main
COPY --from=ui /ui/dist ./src/main/resources/static
RUN mvn -B -DskipTests package \
    && java -Djarmode=tools -jar target/orchestrix-backend-*.jar extract --destination /app \
    && mv /app/orchestrix-backend-*.jar /app/app.jar

FROM eclipse-temurin:21-jre
RUN useradd --system --create-home orchestrix && mkdir /app && chown orchestrix /app
USER orchestrix
WORKDIR /app
COPY --from=build --chown=orchestrix /app ./
# Sized for a 512 MB instance: the heap gets at most half, the rest is class metadata, threads and buffers.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=50 -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xss512k"
# Class data sharing: start the context once without a database, stop, and keep the parsed classes.
# This shortens the cold start, which matters on a small CPU share. See ADR-018.
RUN java $JAVA_OPTS -XX:ArchiveClassesAtExit=app.jsa -Dspring.context.exit=onRefresh \
    -Dspring.flyway.enabled=false -Dspring.jpa.hibernate.ddl-auto=none \
    -Dspring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false \
    -Dspring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect \
    -jar app.jar
EXPOSE 8080
CMD ["sh", "-c", "exec java $JAVA_OPTS -XX:SharedArchiveFile=app.jsa -jar app.jar"]
