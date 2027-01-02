# Stage 1: Build the application
# We use a maven image to compile the code so you don't need Maven installed locally
FROM maven:3.9.15-eclipse-temurin-25 AS build
WORKDIR /app
COPY pom.xml .
# The ikanos-client-* adapters are not part of the image and an operator
# adds their -all jar to /app/lib, except ikanos-client-kafka, built for the
# kafka target below; the ikanos-embedded* modules serve
# framework bridges, not the CLI. Drop them from the reactor
# rather than copying them, so a new client module does not break this build.
RUN sed -i -e 's|<module>modules/ikanos-coverage</module>||g' \
    -e 's|<module>modules/ikanos-rules-tests</module>||g' \
    -e '/<module>modules\/ikanos-client-kafka<\/module>/!s|<module>modules/ikanos-client-[a-z0-9-]*</module>||g' \
    -e 's|<module>modules/ikanos-embedded[a-z0-9-]*</module>||g' pom.xml
COPY modules/ikanos-durable-api ./modules/ikanos-durable-api
COPY modules/ikanos-durable-core ./modules/ikanos-durable-core
COPY modules/ikanos-durable-store-memory ./modules/ikanos-durable-store-memory
COPY modules/ikanos-durable-store-jdbc ./modules/ikanos-durable-store-jdbc
COPY modules/ikanos-tool-approval ./modules/ikanos-tool-approval
COPY modules/ikanos-spec ./modules/ikanos-spec
COPY modules/ikanos-validation ./modules/ikanos-validation
COPY modules/ikanos-engine ./modules/ikanos-engine
COPY modules/ikanos-cli ./modules/ikanos-cli
COPY modules/ikanos-docs ./modules/ikanos-docs
COPY modules/ikanos-tunnel-ziti ./modules/ikanos-tunnel-ziti
COPY modules/ikanos-tool-search ./modules/ikanos-tool-search
# The script runtimes (#748): not in ikanos.jar, built here for the scripting target below
COPY modules/ikanos-script-groovy ./modules/ikanos-script-groovy
COPY modules/ikanos-script-graalvm ./modules/ikanos-script-graalvm
COPY modules/ikanos-script-js ./modules/ikanos-script-js
COPY modules/ikanos-script-python ./modules/ikanos-script-python
# The Kafka connector (#1481): not in ikanos.jar, built here for the kafka target below
COPY modules/ikanos-client-kafka ./modules/ikanos-client-kafka

# Build the jar
RUN mvn clean package -DskipTests

# Stage 2: Create the runtime image
FROM eclipse-temurin:25-jre-alpine AS runtime

RUN apk upgrade --no-cache

LABEL org.opencontainers.image.title="Ikanos" \
      org.opencontainers.image.description="Ikanos Capability Engine." \
      org.opencontainers.image.url="https://github.com/naftiko/ikanos-mcp-framework" \
      org.opencontainers.image.source="https://github.com/naftiko/ikanos-mcp-framework" \
      org.opencontainers.image.licenses="Apache-2.0"
WORKDIR /app

# Copy the built jar from the build stage
COPY --from=build /app/modules/ikanos-cli/target/ikanos.jar ikanos.jar

# Extension directory: every jar in /app/lib joins the class path, so an image built FROM this
# one can add a JDBC driver or an optional module without rebuilding Ikanos. JDBC 4 drivers
# register themselves through their own META-INF/services/java.sql.Driver.
RUN mkdir -p /app/lib

# Run the CLI from the class path rather than with -jar, which would ignore /app/lib, and default
# to the runtime subcommand. The class path is in exec form, so the shell never expands the
# wildcard: the JVM does.
ENTRYPOINT ["java", "-cp", "/app/ikanos.jar:/app/lib/*", "io.ikanos.Cli"]
CMD ["serve"]

# Optional target: the runtime image with every script runtime in /app/lib, for capabilities
# with script steps (#748): docker build --target scripting -f deployment/Dockerfile .
# The JavaScript and Python sets each hold the GraalVM runtime too: the jars they share have the
# same file name and are written once. An image with fewer languages copies fewer sets.
FROM runtime AS scripting
COPY --from=build /app/modules/ikanos-script-groovy/target/lib/ /app/lib/
COPY --from=build /app/modules/ikanos-script-js/target/lib/ /app/lib/
COPY --from=build /app/modules/ikanos-script-python/target/lib/ /app/lib/

# Optional target: the runtime image with the Kafka connector in /app/lib, for capabilities that
# consume Kafka topics (#1481): docker build --target kafka -f deployment/Dockerfile .
FROM runtime AS kafka
COPY --from=build /app/modules/ikanos-client-kafka/target/lib/ /app/lib/

# The default target, built when no --target is given: the runtime image, without script runtimes.
# It must stay the last stage.
FROM runtime AS default
