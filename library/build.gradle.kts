plugins {
    id("com.android.library")
    `maven-publish`
}

android {
    namespace = "iphoneusb"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // Makes the pairing certificates.
    implementation("org.bouncycastle:bcpkix-jdk18on:1.86")
    testImplementation("junit:junit:4.13.2")
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = "com.github.jashparekh"
            artifactId = "android-iphone-usb"
            // JitPack passes the tag it is building.
            version = providers.gradleProperty("version").getOrElse("0.1.0-SNAPSHOT")
            afterEvaluate { from(components["release"]) }
            pom {
                name = "android-iphone-usb"
                description = "Talk to an iPhone or iPad over USB from an Android app."
                url = "https://github.com/jashparekh/android-iphone-usb"
                licenses {
                    license {
                        name = "MIT"
                        url = "https://opensource.org/license/mit"
                    }
                }
            }
        }
    }
}
