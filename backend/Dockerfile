# syntax=docker/dockerfile:1.7

# Image from a jar built beforehand on the host: cd backend && ./gradlew bootJar, then docker build backend.
# The release builds its image from this file, with the jar CI built. The root Dockerfile builds from source on the
# same runtime: the project's Java 21 on a pinned JRE base, Spring Boot layers, a non-root user and container-aware
# JVM flags.
# For another architecture than the host's, pass it to the build: docker build --platform linux/amd64 backend

# --- 1. Spring Boot layer extraction ---
FROM eclipse-temurin:21.0.13.1_2-jre-noble AS layers

WORKDIR /layers
COPY build/libs/OnlineOrder-0.0.1-SNAPSHOT.jar application.jar
RUN java -Djarmode=tools -jar application.jar extract --layers --destination extracted


# --- 2. Runtime ---
FROM eclipse-temurin:21.0.13.1_2-jre-noble

# Ubuntu's package fixes as of this build. The base tag is rebuilt when Docker updates ubuntu:noble, about twice a
# month, and installs its packages without upgrading the others, while the release's image scan fails on a HIGH or
# CRITICAL fix Ubuntu has published since. A local build keeps this layer in its cache: --no-cache fetches again
# (docs/operations.md section 3, "Operating-system packages"). --error-on=any: an archive that cannot be reached is
# otherwise only a warning, and the build would pass with nothing upgraded.
RUN apt-get update --error-on=any \
    && DEBIAN_FRONTEND=noninteractive apt-get upgrade -y \
    && rm -rf /var/lib/apt/lists/*

RUN groupadd --system --gid 10001 onlineorder \
    && useradd --system --uid 10001 --gid onlineorder --home-dir /app --shell /usr/sbin/nologin onlineorder \
    && install -d -o onlineorder -g onlineorder /dumps

WORKDIR /app
COPY --from=layers --chown=10001:10001 /layers/extracted/dependencies/ ./
COPY --from=layers --chown=10001:10001 /layers/extracted/spring-boot-loader/ ./
COPY --from=layers --chown=10001:10001 /layers/extracted/snapshot-dependencies/ ./
COPY --from=layers --chown=10001:10001 /layers/extracted/application/ ./

# G1 is named because the JVM would otherwise choose by container size: below 1792 MB of memory (or with one CPU) it
# takes the Serial collector, so a 1Gi pod and a 2Gi pod ran different collectors. The heap is at most 55% of the
# container memory limit, since the JVM takes about 370 MiB besides the heap here and the kernel kills a container at
# its limit: at 75% a 1Gi pod with a leaking heap was killed before an OutOfMemoryError (docs/operations.md section 3).
# An OutOfMemoryError first writes a heap dump to /dumps/java_pid1.hprof.gz (gzip-compressed, to fit the pod's 1Gi
# volume there), then ends the process so the orchestrator restarts it. GC events go to a rotated file in /tmp
# (5 x 8 MB at most), which every deployment keeps writable, so stdout stays the application's JSON log.
ENV JAVA_OPTS="-XX:+UseG1GC -XX:MaxRAMPercentage=55.0 -XX:InitialRAMPercentage=50.0 -XX:+ExitOnOutOfMemoryError -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/dumps -XX:HeapDumpGzipLevel=1 -Xlog:gc*:file=/tmp/gc.log:time,uptime,level,tags:filecount=5,filesize=8m"

# 8080: application and UI. 8081: actuator when MANAGEMENT_SERVER_PORT=8081 is set; unset, it stays on 8080.
EXPOSE 8080 8081

USER 10001:10001

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/application.jar \"$@\"", "--"]
