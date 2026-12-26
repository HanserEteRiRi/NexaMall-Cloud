FROM maven:3.9.11-eclipse-temurin-25@sha256:407c4423cec0cf2981055bc2c6c0dc211d9605b6669279b95997f2d1c7e91e2c AS builder
WORKDIR /source
ARG MAIN
ARG ROLE
ARG VERSION
COPY . .
RUN set -eu; \
    mkdir /out; \
    case "$ROLE/$MAIN" in pc/PcServer) mv pages /out/ ;; inbox/Inbox) ;; *) exit 1 ;; esac; \
    javac --release 25 -d classes "$MAIN.java"; \
    meta="classes/META-INF/maven/com.nexamall/$ROLE"; mkdir -p "$meta"; \
    printf 'groupId=com.nexamall\nartifactId=%s\nversion=%s\n' "$ROLE" "$VERSION" > "$meta/pom.properties"; \
    printf '<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion><groupId>com.nexamall</groupId><artifactId>%s</artifactId><version>%s</version></project>\n' "$ROLE" "$VERSION" > "$meta/pom.xml"; \
    jar --create --file /out/app.jar --main-class "$MAIN" -C classes .

FROM eclipse-temurin:25-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a
COPY --from=builder /out/ /
ARG REVISION
ARG ROLE
LABEL org.opencontainers.image.revision="$REVISION" org.opencontainers.image.title="$ROLE"
USER 10001:10001
ENTRYPOINT ["java","-jar","/app.jar"]
