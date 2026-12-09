#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
# Smoke test of the Linux native parser libraries in containers: loads pg16 and pg17 in one JVM through the ServiceLoader backend and parses.
# Needs: mvn -o -pl lethe-sql,lethe-parser-native test-compile (after tools/build-native.sh linux-aarch64 linux-x86-64 for both tags). PLATS="linux/arm64 linux/amd64" by default arm64 only.
cd "$(dirname "$0")/.."
KT=$(find ~/.m2/repository/org/jetbrains/kotlin/kotlin-stdlib -name "kotlin-stdlib-*.jar" | grep -v sources | head -1)
JNA=$(find ~/.m2/repository/net/java/dev/jna/jna/5.18.1 -name "jna-5.18.1.jar" | head -1)
for plat in ${PLATS:-linux/arm64}; do
  docker run --rm --platform $plat -v "$PWD":/w -v $HOME/.m2:/m2:ro eclipse-temurin:21-jre bash -c "java -cp /w/lethe-parser-native/target/test-classes:/w/lethe-parser-native/target/classes:/w/lethe-sql/target/classes:${KT/$HOME\/.m2//m2}:${JNA/$HOME\/.m2//m2} com.sunbeamforce.lethe.parser.nativelib.NativeSmokeMainKt 2>&1 | head -8" 
done
