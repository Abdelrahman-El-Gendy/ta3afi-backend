FROM eclipse-temurin:21-jdk AS build
WORKDIR /workspace
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
RUN ./gradlew --no-daemon dependencies > /dev/null 2>&1 || true
COPY src src
# Small build machines (a 2 GB Docker VM) cannot afford a Gradle daemon plus a separate Kotlin daemon: compile in-process with a capped heap.
RUN ./gradlew --no-daemon -Dorg.gradle.jvmargs=-Xmx1g -Pkotlin.compiler.execution.strategy=in-process bootJar -x test

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 1001 ta3afi
WORKDIR /app
COPY --from=build /workspace/build/libs/*.jar app.jar
USER ta3afi
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
