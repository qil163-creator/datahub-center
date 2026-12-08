FROM apache/dolphinscheduler-worker:3.4.2@sha256:a1aa8742686742d50f97fd72604ebc574644f1f47f7c7474975af1fea81b0647
USER root
RUN apt-get update && apt-get install -y --no-install-recommends psmisc python3 && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 24081 dhsync && useradd -m -g dhsync -s /bin/bash dhsync \
    && for role in api-server master-server alert-server worker-server; do test -f /opt/dolphinscheduler/$role/bin/start.sh; done \
    && test -f /opt/dolphinscheduler/tools/bin/upgrade-schema.sh
