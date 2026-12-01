FROM eclipse-temurin:25-jre AS runner_jre
FROM apache/dolphinscheduler-worker:3.4.2@sha256:a1aa8742686742d50f97fd72604ebc574644f1f47f7c7474975af1fea81b0647
USER root
RUN apt-get update && apt-get install -y --no-install-recommends psmisc python3 && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 24081 dhsync && useradd -m -g dhsync -s /bin/bash dhsync \
    && for role in api-server master-server alert-server worker-server; do test -f /opt/dolphinscheduler/$role/bin/start.sh; done \
    && test -f /opt/dolphinscheduler/tools/bin/upgrade-schema.sh
COPY plugin/ /tmp/dbswitch-src/
RUN set -eu; ds=/opt/dolphinscheduler; \
    spi=$(find -L "$ds" -path '*/libs/dolphinscheduler-task-api-3.4.2.jar' -print -quit); test -n "$spi"; \
    mkdir -p "$ds/plugins/task-plugins"; \
    DOLPHINSCHEDULER_HOME=$(dirname "$(dirname "$spi")") sh /tmp/dbswitch-src/build.sh "$ds/plugins/task-plugins/datahub-task-dbswitch-3.4.2.jar"; \
    rm -r /tmp/dbswitch-src
COPY --from=runner_jre /opt/java/openjdk /opt/java25
COPY runner.jar /opt/datahub/dbswitch/lib/runner.jar
COPY --chmod=0755 dbswitch-run.sh /opt/datahub/dbswitch/bin/run
RUN /opt/java25/bin/java -version
