# The Pano Host Minecraft runtime: pano-node plus the one server it supervises, as the sibling
# container a Portal runs per Minecraft workload (`ghcr.io/panomc/pano-node:<version>-mc`).
#
# Same jar as the plain image, started with PANO_NODE_RUNTIME=host-mc. Differences:
# - tini (PID 1, or a subreaper under docker --init) reaps the server's zombies and SIGTERM reaches pano-node;
# - no JDK for the servers: the agent mounts the shared JREs read-only at /opt/java/<major>;
#   the JRE below runs pano-node only, capped at 128 MB (PANO_NODE_JVM_OPTS);
# - libcurl for Bedrock Dedicated (x86-64 only; Mojang ships no arm64 build);
# - the agent talks to pano-node over /run/pano-node/control.sock (mounted from the host).
#
# Build from the repository root, after ./gradlew :Node:shadowJar:
#   docker build -f Node/Dockerfile.mc -t ghcr.io/panomc/pano-node:dev-mc Node
FROM eclipse-temurin:21-jre

LABEL org.opencontainers.image.title="pano-node (Pano Host Minecraft runtime)"
LABEL org.opencontainers.image.description="Runs one Minecraft server for a Pano Host Portal."
LABEL org.opencontainers.image.source="https://github.com/PanoMC/pano"
LABEL org.opencontainers.image.licenses="MIT"

RUN apt-get update \
    && apt-get install -y --no-install-recommends tini libcurl4 ca-certificates \
    && rm -rf /var/lib/apt/lists/*

# The base image's JRE is in /opt/java/openjdk, which the shared JRE mount (/opt/java) hides: move it out.
RUN mv /opt/java/openjdk /opt/pano-node-jre
ENV JAVA_HOME=/opt/pano-node-jre \
    PATH=/opt/pano-node-jre/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

ENV PANO_NODE_DATA=/data \
    PANO_NODE_RUNTIME=host-mc \
    TINI_SUBREAPER=1 \
    PANO_NODE_SINGLE_SERVER=true \
    PANO_NODE_CONTROL_SOCKET=/run/pano-node/control.sock \
    PANO_NODE_JAVA_DIR=/opt/java \
    PANO_NODE_JAVA_AUTO_DOWNLOAD=false \
    PANO_NODE_TOOL_AUTO_DOWNLOAD=true \
    PANO_NODE_PORT_RANGE=25565-25565 \
    PANO_NODE_JVM_OPTS="-Xmx128m -XX:MaxMetaspaceSize=96m -XX:+UseSerialGC -Xss512k"

# Java through the router (or a dedicated IP), Bedrock / Geyser over UDP.
EXPOSE 25565/tcp 19132/udp

RUN groupadd --system --gid 10001 pano \
    && useradd --system --uid 10001 --gid pano --create-home --home-dir /home/pano --shell /usr/sbin/nologin pano \
    && mkdir -p /data /app /run/pano-node /opt/java \
    && chown pano:pano /data /app /run/pano-node

VOLUME /data

WORKDIR /data

COPY --chown=pano:pano build/libs/pano-node.jar /app/pano-node.jar
COPY --chmod=0755 docker-entrypoint.sh /usr/local/bin/pano-node-entrypoint

ENTRYPOINT ["/usr/bin/tini", "--", "/usr/local/bin/pano-node-entrypoint"]
