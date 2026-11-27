FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY . .
RUN mvn -B -ntp package && mkdir /jars && \
    for service in config-server discovery-server api-gateway *-service; do \
      cp "$service/target/$service-1.0.0.jar" "/jars/$service.jar" || exit 1; \
    done

FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /jars /app
COPY config-repo /app/config-repo
ENTRYPOINT ["java", "-XX:ActiveProcessorCount=2", "-Xmx192m", "-jar"]
