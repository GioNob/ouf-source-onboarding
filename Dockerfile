FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src src
COPY contracts contracts
COPY catalogue/*-capabilities.json catalogue/
COPY authorization-sdk authorization-sdk
ARG MAVEN_OPTS
RUN cd authorization-sdk && sha256sum -c SOURCE_SHA256SUMS && timeout --signal=TERM --kill-after=30s 10m mvn -B -ntp clean install
COPY scripts/ci/package-container.sh scripts/ci/package-container.sh
RUN timeout --signal=TERM --kill-after=30s 15m bash scripts/ci/package-container.sh

# Module CI supplies this stage as a named context with the JAR from Maven verify.
FROM scratch AS onboarding-jar
COPY --from=build /build/target/source-onboarding-*.jar /application.jar

FROM eclipse-temurin:21-jre@sha256:0b99b3376fbb50dbf9c0af8535fdd5b8eb0d3fdfc8b1e4967f383b6919f6901a
# USN-8996-1: patch APT before using the runtime image; retries=0 mitigates
# CVE-2026-109518 during the update itself. No live host packages are changed.
# CVE-2026-136270: patch glibc in the runtime image.
# CVE-2026-150246: patch shadow (passwd, login.defs) in the runtime image.
# Ubuntu removes a superseded version from its archive, so an exact pin stops
# building at the next update. Take the current one and require these minimums.
RUN sed -i -E 's#http://(archive|security)\.ubuntu\.com/#https://\1.ubuntu.com/#g' /etc/apt/sources.list.d/ubuntu.sources \
 && apt-get -o Acquire::Retries=0 update --error-on=any \
 && minimums='apt=3.2.1ubuntu0.1 libapt-pkg7.0=3.2.1ubuntu0.1 libc6=2.43-2ubuntu2.8 libc-bin=2.43-2ubuntu2.8 libc-gconv-modules-extra=2.43-2ubuntu2.8 locales=2.43-2ubuntu2.8 passwd=1:4.17.4-2ubuntu3.2 login.defs=1:4.17.4-2ubuntu3.2' \
 && apt-get -o Acquire::Retries=0 install -y --no-install-recommends --only-upgrade $(for item in $minimums; do echo "${item%%=*}"; done) \
 && for item in $minimums; do \
      dpkg --compare-versions "$(dpkg-query -W -f='${Version}' "${item%%=*}")" ge "${item#*=}" || exit 1; \
    done \
 && rm -rf /var/lib/apt/lists/*
# Java is the sole entrypoint; the base-image Pebble Go supervisor is unused.
RUN rm -f /usr/bin/pebble
# Read-only view of the kernel clock discipline, used by the local analysis mandate.
RUN apt-get -o Acquire::Retries=0 update --error-on=any \
 && apt-get install -y --no-install-recommends adjtimex=1.29-12build1 \
 && rm -rf /var/lib/apt/lists/*
RUN useradd --system --uid 10003 --no-create-home onboarding
WORKDIR /app
COPY --from=onboarding-jar /application.jar application.jar
USER 10003:10003
ENTRYPOINT ["java","-jar","/app/application.jar"]
