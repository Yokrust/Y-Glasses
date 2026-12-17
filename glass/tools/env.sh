# Uso: source tools/env.sh   (desde glass/)
# Toolchain local: JDK 17 + Android SDK instalado con Homebrew (android-commandlinetools).
export JAVA_HOME="${JAVA_HOME_17:-/Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
