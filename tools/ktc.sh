#!/bin/sh
# Compile Kotlin with the compiler bundled inside Gradle (no network, no Android SDK).
# usage: tools/ktc.sh <out-dir> <classpath-extra> <sources...>
L=/opt/gradle/lib
OUT=$1; CPX=$2; shift 2
CP=$L/kotlin-compiler-embeddable-2.0.21.jar:$L/kotlin-stdlib-2.0.21.jar:$L/kotlin-script-runtime-2.0.21.jar:$L/kotlin-reflect-2.0.21.jar:$L/kotlin-daemon-embeddable-2.0.21.jar:$(ls $L/trove4j*.jar $L/annotations-*.jar $L/kotlinx-coroutines-core-jvm*.jar 2>/dev/null | tr '\n' ':')
exec java -cp "$CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 -cp "$L/kotlin-stdlib-2.0.21.jar:$CPX" -d "$OUT" "$@"
