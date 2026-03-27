# Simple Broadcaster (Android)

## Prerequisites

- **JDK 17** (required for Android Gradle Plugin 8.x). Install a JDK 17 distribution for your OS.
- **Android SDK** (Android Studio installs this, or use the command-line tools).

Do **not** rely on a machine-specific `org.gradle.java.home` in `gradle.properties`; that breaks teammates on other operating systems. Use **`JAVA_HOME`** instead.

## Build from the command line

Set `JAVA_HOME` to your JDK 17 installation, then:

```bash
./gradlew :app:assembleDebug
```

On **Windows** (PowerShell):

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-17.0.13.11-hotspot"
.\gradlew.bat :app:assembleDebug
```

(Adjust the path to match your installed JDK.)

## Build from Android Studio

Open the project folder; use **File → Settings → Build, Execution, Deployment → Build Tools → Gradle** and ensure the Gradle JDK is **17** or newer. Studio often works without extra `JAVA_HOME` configuration.
