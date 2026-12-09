FROM alpine:3.22.1
RUN wget -q -O /agent.jar https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v2.16.0/opentelemetry-javaagent.jar
ENTRYPOINT ["sh", "-ec", "cp /agent.jar /otel-agent/agent.tmp && chmod 444 /otel-agent/agent.tmp && mv -f /otel-agent/agent.tmp /otel-agent/opentelemetry-javaagent.jar"]
