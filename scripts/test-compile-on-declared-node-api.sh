#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# Compiles this plugin and its tests against the Node API version pom.xml names: the oldest one the
# plugin declares it works with. A test run on a newer Modcron version sets
# -Dmodcron.node-api.version to that version's Node API and so never compiles against the declared
# one: a test that uses something newer passes there.
#
#   scripts/test-compile-on-declared-node-api.sh [Maven options, such as -Dmaven.repo.local=DIR]
#
# Works on a copy, so target/ is left as it is. Runs no test.
set -eu
cd "$(dirname "$0")/.."
case " $* ${MAVEN_OPTS:-} ${MAVEN_ARGS:-} " in
  *modcron.node-api.version*)
    echo "test-compile-on-declared-node-api.sh: the Node API version comes from pom.xml here, not from an option" >&2
    exit 2 ;;
  *maven.test.skip*)
    echo "test-compile-on-declared-node-api.sh: maven.test.skip is set (in an option, MAVEN_ARGS or MAVEN_OPTS), so Maven would not compile the tests: run the script without it" >&2
    exit 2 ;;
esac
declared=$(sed -n 's:.*<modcron.node-api.version>\(.*\)</modcron.node-api.version>.*:\1:p' pom.xml)
[ -n "$declared" ] || { echo "test-compile-on-declared-node-api.sh: pom.xml names no Node API version" >&2; exit 2; }
copy=$(mktemp -d)
trap 'rm -rf "$copy"' EXIT
cp -R pom.xml LICENSE NOTICE scripts src "$copy"
cd "$copy"
if mvn -B -q "$@" test-compile; then
  # maven.test.skip can also come from Maven's settings: then nothing was checked
  if [ -z "$(find target/test-classes -name '*.class' 2>/dev/null | head -n 1)" ]; then
    echo "test-compile-on-declared-node-api.sh: Maven did not compile the tests, so the script cannot say whether they compile" >&2
    exit 1
  fi
  echo "The plugin and its tests compile against Node API $declared"
else
  echo "test-compile-on-declared-node-api.sh: does not compile against Node API $declared, the Node API version pom.xml names" >&2
  exit 1
fi
