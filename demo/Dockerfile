# Built from an existing `./gradlew :node:installDist`, so the image needs no Gradle.
FROM eclipse-temurin:17-jre
COPY node/build/install/relaymesh /opt/relaymesh
WORKDIR /data
ENTRYPOINT ["sh", "-c", "rm -f /tmp/ctl && mkfifo /tmp/ctl && exec /opt/relaymesh/bin/relaymesh --data /data --ctl /tmp/ctl \"$@\"", "relaymesh"]
