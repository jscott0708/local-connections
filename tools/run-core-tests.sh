#!/bin/sh
# Compiles the pure-Kotlin core and runs its JUnit tests with the Kotlin compiler bundled in Gradle.
# Works offline, no Android SDK needed.  usage: tools/run-core-tests.sh [sample-fit-dir]
cd "$(dirname "$0")/.."; L=/opt/gradle/lib; B=${TMPDIR:-/tmp}/ims-core-build
rm -rf $B; mkdir -p $B/main $B/test
tools/ktc.sh $B/main "" app/src/main/java/org/ims/runlogger/core || exit 1
tools/ktc.sh $B/test "$B/main:$L/junit-4.13.2.jar" app/src/test/java/org/ims/runlogger/core || exit 1
CLASSES=$(cd $B/test && find . -name '*Tests.class' | sed 's#^\./##; s#\.class$##; s#/#.#g' | tr '\n' ' ')
exec java ${1:+-Dfit.sample.dir=$1} ${REAL_LOG:+-Dreal.log=$REAL_LOG} -cp "$B/test:$B/main:$L/kotlin-stdlib-2.0.21.jar:$L/junit-4.13.2.jar:$L/hamcrest-core-1.3.jar" org.junit.runner.JUnitCore $CLASSES
