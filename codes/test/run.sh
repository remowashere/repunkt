#!/bin/bash
# Run the plain-Java OTP checks on this computer (JDK 17). Not part of the APK.
set -euo pipefail
K="$(cd "$(dirname "$0")/.." && pwd)"
[ -z "${JAVA_HOME:-}" ] && [ -d /opt/homebrew/opt/openjdk@17 ] && export JAVA_HOME=/opt/homebrew/opt/openjdk@17
[ -n "${JAVA_HOME:-}" ] && export PATH="$JAVA_HOME/bin:$PATH"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
javac -encoding UTF-8 -d "$OUT" "$K/src/com/repunkt/codes/Otp.java" "$K/test/com/repunkt/codes/OtpTest.java"
java -cp "$OUT" com.repunkt.codes.OtpTest
