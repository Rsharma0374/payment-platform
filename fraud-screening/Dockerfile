FROM eclipse-temurin:21-jre-alpine
RUN addgroup -g 1000 -S app && adduser -u 1000 -S app -G app
WORKDIR /app
COPY target/fraud-screening.jar app.jar
USER app
# the prod profile binds loopback by default; inside a container the published port needs all interfaces
ENV BIND_ADDRESS=0.0.0.0
EXPOSE 10013
# actuator is served only on the loopback management port (public port + 10000); the check runs inside the container
HEALTHCHECK --interval=30s --timeout=5s --start-period=40s --retries=3 \
  CMD wget -qO- http://127.0.0.1:20013/actuator/health/liveness || exit 1
ENTRYPOINT ["java", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=75.0", "-jar", "app.jar"]
