FROM eclipse-temurin:25-jre-noble
ARG DATAHUB_SERVICE
ENV SPRING_CONFIG_ADDITIONAL_LOCATION=file:/etc/datahub/config/,file:/etc/datahub/services/${DATAHUB_SERVICE}/
WORKDIR /opt/datahub
COPY app.jar ./app.jar
USER 10001:10001
ENTRYPOINT ["java", "-jar", "/opt/datahub/app.jar"]
