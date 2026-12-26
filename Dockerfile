FROM maven:3.9.11-eclipse-temurin-25@sha256:407c4423cec0cf2981055bc2c6c0dc211d9605b6669279b95997f2d1c7e91e2c AS builder
WORKDIR /source
COPY . .
ARG SERVICE
ARG CACHE_ID=nexamall
RUN --mount=type=cache,id=${CACHE_ID},target=/root/.m2,sharing=locked \
    case "$SERVICE" in inventory|payment|channel|trade|identity|gateway|merchant) ;; *) exit 1 ;; esac && \
    mvn -B -ntp -pl "$SERVICE-service" -am -Dmaven.test.skip=true package && \
    java -Djarmode=tools -jar "$SERVICE-service"/target/*-SNAPSHOT.jar extract \
      --layers --destination /layers --application-filename app.jar --libraries app/lib/

FROM eclipse-temurin:25-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a
WORKDIR /app
COPY --from=builder /layers/dependencies/ /
COPY --from=builder /layers/snapshot-dependencies/ /
COPY --from=builder /layers/application/ /
ARG REVISION
ARG SERVICE
LABEL org.opencontainers.image.revision="${REVISION}" org.opencontainers.image.title="${SERVICE}-service"
USER 10001:10001
ENTRYPOINT ["java","-jar","/app.jar"]
