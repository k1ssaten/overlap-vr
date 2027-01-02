#!/usr/bin/env bash
set -euo pipefail
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
jar=$work/tla2tools.jar
curl --fail --silent --show-error --location --max-time 90 --max-filesize 10000000 \
    https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar -o "$jar"
echo "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88  $jar" | shasum -a 256 -c -
cd docs/development/models
for model in *.tla; do
    java -Xmx1100m -XX:ActiveProcessorCount=3 -XX:+UseSerialGC -cp "$jar" tlc2.TLC \
        -workers 1 -metadir "$work/${model%.tla}" -config Safety.cfg "${model%.tla}"
done
