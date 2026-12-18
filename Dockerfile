FROM eclipse-temurin:21-jre-noble@sha256:4a673699672c04b06a19246c9e8e9ddfc2ef1bfc92a9a0848700703029a4f28b
ARG APP_VERSION=1.3.1
ARG APP_REVISION=local
LABEL org.opencontainers.image.title="Enterprise MCP Publisher" \
      org.opencontainers.image.source="https://github.com/jhzhfree/enterprise-mcp" \
      org.opencontainers.image.version="${APP_VERSION}" \
      org.opencontainers.image.revision="${APP_REVISION}"
WORKDIR /opt/emp
RUN install -d -o 10001 -g 10001 -m 0700 /var/lib/enterprise-mcp
COPY --chown=10001:10001 backend/target/enterprise-mcp.jar ./enterprise-mcp.jar
USER 10001:10001
ENV SPRING_PROFILES_ACTIVE=production EMP_BIND=0.0.0.0 \
    EMP_DB_URL=jdbc:sqlite:/var/lib/enterprise-mcp/enterprise-mcp.db
EXPOSE 8443 9091
ENTRYPOINT ["java", "-jar", "/opt/emp/enterprise-mcp.jar"]
