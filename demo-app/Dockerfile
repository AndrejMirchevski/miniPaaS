# MiniPaaS build for Maven/Java 21 apps.
# NOTE: no "# syntax=" line on purpose: that would download the Dockerfile frontend
# image from Docker Hub and break offline builds. The built-in frontend supports
# RUN --mount and named contexts.
#
# Build with the pre-warmed Maven repo as a named context:
#   docker build --build-context m2=$HOME/minipaas/m2-repo -t <image> .

FROM maven:3-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY src ./src
# The host repo is mounted read-write, but writes are discarded after this step,
# so a build can never modify the shared cache.
RUN --mount=type=bind,from=m2,target=/m2,rw \
    mvn -B -Dmaven.repo.local=/m2 package -DskipTests

FROM eclipse-temurin:21-jre
COPY --from=build /src/target/app.jar /app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app.jar"]
