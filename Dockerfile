FROM maven:3.9.11-eclipse-temurin-25@sha256:407c4423cec0cf2981055bc2c6c0dc211d9605b6669279b95997f2d1c7e91e2c AS builder
WORKDIR /source
COPY . .
ARG SERVICE
ARG CACHE_ID=nexamall
ARG PC_ACCOUNT=false
RUN --mount=type=cache,id=${CACHE_ID},target=/root/.m2,sharing=locked \
    case "$SERVICE" in inventory|payment|channel|trade|identity|gateway|merchant) ;; *) exit 1 ;; esac && \
    mvn -B -ntp -pl "$SERVICE-service" -am -Dmaven.test.skip=true package && \
    java -Djarmode=tools -jar "$SERVICE-service"/target/*-SNAPSHOT.jar extract \
      --layers --destination /layers --application-filename app.jar --libraries app/lib/

RUN if [ "$SERVICE:$PC_ACCOUNT" = "identity:true" ]; then \
      mkdir -p /layers/application/pages/account/assets && \
      cp web/apps/account/dist/index.html /layers/application/pages/account/ && \
      cp web/apps/account/dist/assets/*.js web/apps/account/dist/assets/*.css /layers/application/pages/account/assets/; \
    fi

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
