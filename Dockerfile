#Build
FROM maven:3.9-eclipse-temurin-21-alpine AS build
WORKDIR /app
COPY pom.xml .
RUN mvn dependency:go-offline -B
COPY src ./src
RUN mvn clean package -DskipTests -B \
    && java -Djarmode=tools -jar target/indica-filmes-1.0.0.jar extract --destination /app/extracted \
    && cd /app/extracted \
    && (MONGODB_URI=mongodb://localhost:27017 \
        java -Dspring.context.exit=onRefresh -XX:ArchiveClassesAtExit=/app/extracted/app.jsa \
        -cp '/app/extracted/indica-filmes-1.0.0.jar:/app/extracted/lib/*' \
        br.com.blade.indicafilme.IndicaFilmesApplication || true) \
    && touch /app/extracted/app.jsa

# Runtime
FROM eclipse-temurin:21-jre-alpine
ENV JAVA_OPTS="-Xms64m -Xmx256m -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=48m -XX:MaxDirectMemorySize=32m -Xss512k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:+ExitOnOutOfMemoryError -Dspring.jmx.enabled=false"
RUN addgroup -S app && adduser -S -G app app
COPY --from=build --chown=app:app /app/extracted /app/extracted
EXPOSE 8080
USER app
ENTRYPOINT ["sh", "-c", "if [ -s /app/extracted/app.jsa ]; then CDS_OPTS='-Xshare:auto -XX:SharedArchiveFile=/app/extracted/app.jsa'; else CDS_OPTS='-Xshare:auto'; fi; exec java $JAVA_OPTS $CDS_OPTS -cp '/app/extracted/indica-filmes-1.0.0.jar:/app/extracted/lib/*' br.com.blade.indicafilme.IndicaFilmesApplication"]