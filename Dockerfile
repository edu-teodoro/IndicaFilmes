#Build
FROM maven:3.9-eclipse-temurin-21-alpine AS build
WORKDIR /app
COPY pom.xml .
RUN mvn dependency:go-offline -B
COPY src ./src
RUN mvn clean package -DskipTests -B \
    && java -Djarmode=tools -jar target/indica-filmes-1.0.0.jar extract --destination /app/extracted

# Runtime and AppCDS training use the same JDK distribution and build.
FROM eclipse-temurin:21-jre-alpine AS runtime
ENV JAVA_OPTS="-Xms64m -Xmx256m -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=48m -XX:MaxDirectMemorySize=32m -Xss512k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:+ExitOnOutOfMemoryError -Dspring.jmx.enabled=false"
RUN addgroup -S app && adduser -S -G app app
COPY --from=build --chown=app:app /app/extracted /app/extracted
USER app

RUN if MONGODB_URI=mongodb://localhost:27017 java $JAVA_OPTS \
        -Xlog:cds=info \
        -Dspring.context.exit=onRefresh \
        -XX:ArchiveClassesAtExit=/app/extracted/app.jsa \
        -jar /app/extracted/indica-filmes-1.0.0.jar; then \
      if [ -s /app/extracted/app.jsa ]; then \
        if ! MONGODB_URI=mongodb://localhost:27017 java $JAVA_OPTS \
            -Xlog:cds=info \
            -Xshare:on \
            -XX:SharedArchiveFile=/app/extracted/app.jsa \
            -Dspring.context.exit=onRefresh \
            -jar /app/extracted/indica-filmes-1.0.0.jar; then \
          rm -f /app/extracted/app.jsa; \
          echo "AppCDS validation failed; archive removed."; \
        else \
          echo "AppCDS validation passed."; \
        fi; \
      else \
        echo "AppCDS training produced no archive; continuing without CDS."; \
      fi; \
    else \
      rm -f /app/extracted/app.jsa; \
      echo "AppCDS training failed; continuing without CDS."; \
    fi

EXPOSE 8080
ENTRYPOINT ["sh", "-c", "if [ -s /app/extracted/app.jsa ]; then CDS_OPTS='-Xshare:auto -XX:SharedArchiveFile=/app/extracted/app.jsa'; else CDS_OPTS='-Xshare:auto'; fi; exec java $JAVA_OPTS $CDS_OPTS -jar /app/extracted/indica-filmes-1.0.0.jar"]