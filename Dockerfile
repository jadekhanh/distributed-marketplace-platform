# syntax=docker/dockerfile:1
#
# One reusable multi-stage Dockerfile for all nine services.
#
#   docker build --build-arg SERVICE_MODULE=auth-service -t <tag> .
#
# SERVICE_MODULE: order-service | inventory-service | payment-service | auth-service |
#                 catalog-service | cart-service | seller-service | notification-service |
#                 review-service
#
# Requires BuildKit (default in current Docker) for the Maven cache mount.
# Contains no secrets and no environment-specific configuration: everything
# (database, JWT, service keys, URLs) is supplied at run time.

# Base images are pinned by digest, and the same two values are pinned in .github/workflows/release.yml
# (scripts/release/test_release.py fails if they differ).
ARG MAVEN_IMAGE=maven:3.9-eclipse-temurin-21@sha256:99e61abcff91a9b1333463bd8451fb18495d6eba9250ac66a338b518f8278320
ARG JRE_IMAGE=eclipse-temurin:21-jre@sha256:29a28010cbba870b62ada5c495c258393aef8476c9ba886059de4901024bbd6b

# ---------------------------------------------------------------- build stage
FROM ${MAVEN_IMAGE} AS build

ARG SERVICE_MODULE=order-service

WORKDIR /build

# The reactor needs every module's pom (the root pom lists all modules) and
# the sources of the selected module plus its reactor dependencies. The whole
# repository (minus .dockerignore) is copied in one layer: splitting poms from
# sources was measured and gave no benefit over the Maven cache mount below,
# which already keeps downloaded dependencies across source changes.
COPY . .

# -pl/-am builds the selected service and the modules it depends on
# (shared-kafka-events, shared-internal-auth; order-service also pulls
# inventory-service and payment-service because of its test-scope dependencies).
# Tests are not run or compiled here: CI/`mvn verify` does that.
RUN --mount=type=cache,target=/root/.m2/repository,id=marketplace-m2 \
    mvn -B -ntp -q -Dmaven.test.skip=true -pl ${SERVICE_MODULE} -am package \
 && mkdir -p /out \
 && cp ${SERVICE_MODULE}/target/*-exec.jar /out/app.jar

# -------------------------------------------------------------- runtime stage
FROM ${JRE_IMAGE} AS runtime

# Nothing that differs between services or commits may be declared before the two RUN steps below: the nine images
# then share those layers, so they are built, stored and downloaded once (scripts/release/test_release.py checks).

# Ubuntu security updates that the pinned base image does not have yet. The packages come from the Ubuntu
# snapshot service as of one moment, so a rebuild of a commit installs the same versions.
# To take newer fixes, move UBUNTU_SNAPSHOT forward (and the JRE_IMAGE digest when a newer base is published),
# rebuild, and check a new image scan. The versions checked at the end are minimums.
ARG UBUNTU_SNAPSHOT=20261229T000000Z
RUN export DEBIAN_FRONTEND=noninteractive \
 && apt-get update --snapshot "${UBUNTU_SNAPSHOT}" -o APT::Update::Error-Mode=any \
 && apt-get upgrade --snapshot "${UBUNTU_SNAPSHOT}" -y --no-install-recommends \
        -o APT::Get::Always-Include-Phased-Updates=true \
 && rm -rf /var/lib/apt/lists/* /var/cache/apt/* /var/log/apt /var/log/dpkg.log \
 # fail the build rather than ship without the fixes (USN-9884-1 perl; OpenSSL)
 && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' perl-base)" ge 5.40.1-7ubuntu0.7 \
 && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' libssl3t64)" ge 3.5.5-1ubuntu3.8

# Non-root user with an explicit numeric UID/GID. No login shell, no home directory.
RUN groupadd --system --gid 10001 app \
 && useradd --system --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin app

# from here on the images differ
ARG SERVICE_MODULE=order-service
LABEL org.opencontainers.image.title="${SERVICE_MODULE}" \
      org.opencontainers.image.description="Distributed marketplace platform service"

WORKDIR /app
# Read-only for the application user (owned by root).
COPY --from=build /out/app.jar /app/app.jar

# Memory and other JVM flags are overridable at run time (-e JDK_JAVA_OPTIONS=...).
# MaxRAMPercentage=50: heap ceiling is half the container limit; measured non-heap memory (metaspace,
# code cache, thread stacks, buffers) is 250-330 MiB, so a 70% heap could not fit a 512-640 MiB limit.
# UseSerialGC is pinned because the JVM only picks it by itself below 1792 MiB / 2 CPUs; a larger
# limit would silently switch to G1, measured at +110-150 MiB per service for no benefit at this size.
# The launcher reads this variable itself, so the entrypoint needs no shell.
ENV JDK_JAVA_OPTIONS="-XX:MaxRAMPercentage=50 -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError"

# The commit this image was built from, for catalog-service's platformRelease query. The release build passes it and
# refuses an image that reports anything else; what is deployed is identified by image digest, not by this.
ARG REVISION=unknown
ENV PLATFORM_REVISION="${REVISION}"

USER 10001:10001

# The listening port is set per service with SERVER_PORT (8080-8088).
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
