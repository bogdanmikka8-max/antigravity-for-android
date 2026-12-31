#!/usr/bin/env bash
# Generates the release keystore used to sign the APK.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p keystore
keytool -genkeypair -v \
  -keystore keystore/antigravity.jks \
  -alias antigravity \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -storepass antigravity -keypass antigravity \
  -dname "CN=Antigravity Client, OU=Dev, O=emko, C=RU"
echo "Keystore created: keystore/antigravity.jks"
