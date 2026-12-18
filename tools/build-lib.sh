#!/bin/bash
# Shared build setup for repunkt's apps, sourced (".") by each app's build.sh — not run directly.
# Exports: ROOT, SDK, BT (build-tools dir), JAR (android.jar), LAMBDA (lambda stub for javac),
#          KS/KP/KA (signing keystore, password, alias).
#
# Override via environment:
#   ANDROID_SDK   Android SDK with platforms/android-27 and build-tools/<BUILD_TOOLS>  (default: <repo>/sdk)
#   BUILD_TOOLS   build-tools version                                                  (default: 36.0.0)
#   JAVA_HOME     JDK 17                                                               (default: Homebrew openjdk@17)
#   MP02_KEYSTORE, MP02_KEYPASS, MP02_KEY_ALIAS   signing key (see below)
#
# Apps must be signed with the SAME key they were first installed with, or updates won't install.
# If no keystore is found a development one is generated at keys/debug.jks (kept out of git).

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
[ -z "${JAVA_HOME:-}" ] && [ -d /opt/homebrew/opt/openjdk@17 ] && export JAVA_HOME=/opt/homebrew/opt/openjdk@17
[ -n "${JAVA_HOME:-}" ] && export PATH="$JAVA_HOME/bin:$PATH"

SDK="${ANDROID_SDK:-$ROOT/sdk}"
BT="$SDK/build-tools/${BUILD_TOOLS:-36.0.0}"
JAR="$SDK/platforms/android-27/android.jar"
[ -f "$JAR" ] || { echo "android.jar missing: $JAR (set ANDROID_SDK, see README)" >&2; exit 1; }
[ -x "$BT/aapt2" ] || { echo "build-tools missing: $BT" >&2; exit 1; }

# android.jar has no java.lang.invoke.LambdaMetafactory, which javac wants for lambdas.
# A stub is enough to compile; d8 replaces the lambdas with its own classes anyway.
LAMBDA="$SDK/lambdastub/out"
if [ ! -f "$LAMBDA/java/lang/invoke/LambdaMetafactory.class" ]; then
  mkdir -p "$SDK/lambdastub/src/java/lang/invoke" "$LAMBDA"
  cat > "$SDK/lambdastub/src/java/lang/invoke/LambdaMetafactory.java" <<'JAVA'
package java.lang.invoke;
/** Compile-time stub only; never executed. */
public final class LambdaMetafactory {
    public static final int FLAG_SERIALIZABLE = 1, FLAG_MARKERS = 2, FLAG_BRIDGES = 4;
    private LambdaMetafactory() { }
    public static CallSite metafactory(MethodHandles.Lookup caller, String invokedName, MethodType invokedType,
            MethodType samMethodType, MethodHandle implMethod, MethodType instantiatedMethodType) {
        throw new UnsupportedOperationException();
    }
    public static CallSite altMetafactory(MethodHandles.Lookup caller, String invokedName, MethodType invokedType,
            Object... args) {
        throw new UnsupportedOperationException();
    }
}
JAVA
  javac -source 8 -target 8 -Xlint:-options -bootclasspath "$JAR" -d "$LAMBDA" \
    "$SDK/lambdastub/src/java/lang/invoke/LambdaMetafactory.java" >&2
fi

# Signing key
KS="${MP02_KEYSTORE:-$ROOT/keys/debug.jks}"
KA="${MP02_KEY_ALIAS:-mp02}"
if [ -n "${MP02_KEYPASS:-}" ]; then KP="$MP02_KEYPASS"
elif [ -f "$ROOT/keys/keypass" ]; then KP="$(cat "$ROOT/keys/keypass")"
else KP=""; fi
if [ ! -f "$KS" ]; then
  [ -n "${MP02_KEYSTORE:-}" ] && { echo "keystore missing: $KS" >&2; exit 1; }
  mkdir -p "$ROOT/keys"
  if [ -z "$KP" ]; then KP="$(head -c 18 /dev/urandom | base64 | tr -dc 'A-Za-z0-9')"; ( umask 077; printf '%s' "$KP" > "$ROOT/keys/keypass" ); fi
  echo "Generating development key $KS (local builds only; do not share or commit)" >&2
  keytool -genkeypair -keystore "$KS" -storepass "$KP" -keypass "$KP" -alias "$KA" \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=repunkt dev" >/dev/null
fi
[ -n "$KP" ] || { echo "no password for $KS (set MP02_KEYPASS or keys/keypass)" >&2; exit 1; }
