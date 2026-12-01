#!/bin/sh
set -eu

ds_home=${DOLPHINSCHEDULER_HOME:-/opt/dolphinscheduler}
jdk_bin=${JAVA_HOME:?请设置编译用 JDK 的 JAVA_HOME}/bin
output=${1:?需要指定插件 JAR 的输出路径}
source_dir=$(CDPATH='' cd "$(dirname "$0")" && pwd)
test -f "$ds_home/libs/dolphinscheduler-task-api-3.4.2.jar"
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
mkdir "$stage/classes" "$stage/tests"
"$jdk_bin/javac" -proc:none -encoding UTF-8 -source 8 -target 8 -classpath "$ds_home/libs/*" \
    -d "$stage/classes" "$source_dir"/src/*.java
"$jdk_bin/jar" cf "$stage/plugin.jar" -C "$stage/classes" . -C "$source_dir" META-INF
"$jdk_bin/javac" -proc:none -encoding UTF-8 -source 8 -target 8 -classpath "$stage/plugin.jar:$ds_home/libs/*" \
    -d "$stage/tests" "$source_dir"/test/*.java
"$jdk_bin/java" -cp "$stage/tests:$stage/plugin.jar:$ds_home/libs/*" cn.iocoder.yudao.runtime.dbswitch.DbSwitchPluginContractTest
cp "$stage/plugin.jar" "$output"
