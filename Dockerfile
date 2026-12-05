# ---- Build stage ----
# Uses the JDK image plus the Maven Wrapper already vendored in the repository, so the build needs no
# extra base image and the Maven version stays identical to local runs (`./mvnw`).
#
# `dependency:resolve` is used instead of `dependency:go-offline`: the latter also resolves the
# dependency plugin's own transitive artifacts and kept failing on this network, while a plain resolve
# only needs the project's dependencies and is retried aggressively.
FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN chmod +x mvnw \
    && ./mvnw -B -q -Dmaven.wagon.http.retryHandler.count=5 -Dmaven.wagon.httpconnectionManager.ttlSeconds=120 \
       dependency:resolve

COPY src ./src
RUN ./mvnw -B -q -Dmaven.wagon.http.retryHandler.count=5 -DskipTests package

# ---- Runtime stage ----
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S app && adduser -S app -G app
COPY --from=build /app/target/eventflow-*.jar app.jar
USER app
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
