#!/bin/sh
set -eu

exec "${DBSWITCH_JAVA_HOME:-/opt/java25}/bin/java" -Xms32m -Xmx256m --enable-native-access=ALL-UNNAMED \
    -Djava.util.logging.config.file=/dev/null \
    -jar /opt/datahub/dbswitch/lib/runner.jar "$@"
