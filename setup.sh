#!/bin/bash
# Dựng cấu trúc project Gradle từ các file phẳng ở thư mục gốc
set -e
P=app/src/main/java/com/example/framegen
mkdir -p $P app/src/main
cp MainActivity.kt FrameGenService.kt FrameGenRenderer.kt $P/
sed '/^<!--/d' AndroidManifest.xml > app/src/main/AndroidManifest.xml

cat > settings.gradle <<'EOT'
pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "FrameGen"
include(":app")
EOT

cat > build.gradle <<'EOT'
plugins {
    id 'com.android.application' version '8.5.2' apply false
    id 'org.jetbrains.kotlin.android' version '1.9.24' apply false
}
EOT

cat > gradle.properties <<'EOT'
android.useAndroidX=true
org.gradle.jvmargs=-Xmx2g
EOT

cat > app/build.gradle <<'EOT'
plugins {
    id 'com.android.application'
    id 'org.jetbrains.kotlin.android'
}
android {
    namespace 'com.example.framegen'
    compileSdk 34
    defaultConfig {
        applicationId 'com.example.framegen'
        minSdk 30
        targetSdk 34
        versionCode 1
        versionName '1.0'
    }
    compileOptions {
        sourceCompatibility JavaVersion.VERSION_17
        targetCompatibility JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = '17' }
}
dependencies {
    implementation 'androidx.appcompat:appcompat:1.6.1'
    implementation 'androidx.core:core-ktx:1.12.0'
}
EOT
