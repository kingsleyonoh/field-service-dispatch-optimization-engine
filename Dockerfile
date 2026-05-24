FROM sbtscala/scala-sbt:eclipse-temurin-21.0.6_7_1.10.7_3.6.3 AS build
WORKDIR /app
COPY build.sbt ./
COPY project ./project
RUN sbt update
COPY . .
RUN sbt assembly

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
ENV APP_ENV=production PORT=8080
COPY --from=build /app/target/scala-*/field-service-dispatch-optimization-engine*.jar /app/app.jar
EXPOSE 8080
CMD ["java", "-jar", "/app/app.jar"]
