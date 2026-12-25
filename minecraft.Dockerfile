# Use Eclipse Temurin JRE 25 (OpenJDK)
FROM eclipse-temurin:25-jre

# fontconfig + DejaVu: the terrain map renderer (java.awt) draws coordinate and contour labels
RUN apt-get update && apt-get install -y curl gosu tmux fontconfig fonts-dejavu-core && rm -rf /var/lib/apt/lists/*

# Set working directory
WORKDIR /minecraft

# Create minecraft user for security
RUN groupadd -r minecraft && useradd -r -g minecraft -m -d /minecraft minecraft

# Create image-owned distribution directory and runtime directories
RUN mkdir -p /opt/minecraft-dist/mods /minecraft/logs /minecraft/world

# Copy the Fabric server launcher from mods directory
COPY mods/fabric-server-launch.jar /opt/minecraft-dist/fabric-server-launch.jar

# Staged by ./gradlew prepareDocker from remapJar (including shadow dependencies).
COPY build/docker/mcpapi.jar /opt/minecraft-dist/mods/mcpapi.jar

# Pinned: mods/ may still hold a Fabric API for an older Minecraft version
COPY mods/fabric-api-0.170.1+26.4.1.jar /opt/minecraft-dist/mods/

# Copy server configuration files
COPY server.properties eula.txt /opt/minecraft-dist/
COPY minecraft-entrypoint.sh /usr/local/bin/minecraft-entrypoint.sh

# Set proper ownership
RUN chown -R minecraft:minecraft /minecraft /opt/minecraft-dist \
    && chmod +x /usr/local/bin/minecraft-entrypoint.sh

# Expose Minecraft server port and API port
EXPOSE 25565 7070

# Set JVM options
ENV JAVA_OPTS="-Xmx2G -Xms1G -XX:+UseG1GC -XX:+UseStringDeduplication"

# Health check for the API server
HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
    CMD curl -f http://localhost:7070/api/world/players || exit 1

ENTRYPOINT ["/usr/local/bin/minecraft-entrypoint.sh"]

# Server command; the entrypoint runs it inside tmux
CMD ["java", "-Xmx2G", "-Xms1G", "-jar", "fabric-server-launch.jar", "nogui"]
