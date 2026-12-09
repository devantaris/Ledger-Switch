# Multi-stage build shared by both services. Pick the module with --build-arg MODULE=...
FROM eclipse-temurin:21-jdk AS build
ARG MODULE
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY ledgerswitch-app/pom.xml ledgerswitch-app/pom.xml
COPY mock-psp/pom.xml mock-psp/pom.xml
RUN chmod +x mvnw && ./mvnw -q -B -pl ${MODULE} -am dependency:go-offline -DskipTests || true
COPY ledgerswitch-app/src ledgerswitch-app/src
COPY mock-psp/src mock-psp/src
RUN ./mvnw -q -B -pl ${MODULE} -am package -DskipTests && cp ${MODULE}/target/${MODULE}-*.jar /app.jar

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 app
USER app
COPY --from=build /app.jar /app.jar
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75"
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app.jar"]
