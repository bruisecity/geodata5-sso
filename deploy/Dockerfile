# geodata5-sso runtime image
FROM eclipse-temurin:21-jre
WORKDIR /app

# D3 (deploy gate, 2026-12-01): the image used to COPY only app.jar, and docker-compose set
# SPRING_PROFILES_ACTIVE=prod without providing any prod configuration. `unzip -l app.jar |
# grep application-prod.yml` returned nothing, so the prod profile switched a *name* and loaded
# no file: dual data sources, STRICT service registry, captcha enforcement, cookie-secure and the
# GEODATA5SSID session cookie were all silently inactive while the container reported itself as
# "prod". The overlay is now part of the image and pointed at explicitly, because relying on
# Spring Boot's default `optional:file:./config/` scan makes correctness depend on WORKDIR.
COPY target/geodata5-sso.jar app.jar
COPY deploy/application-prod.yml /app/config/application-prod.yml
ENV SPRING_CONFIG_ADDITIONAL_LOCATION=file:/app/config/

# Non-root
USER 1000
EXPOSE 9000
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75"
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
