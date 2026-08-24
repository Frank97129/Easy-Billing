import org.gradle.api.publish.maven.MavenPublication

plugins {
    alias(libs.plugins.android.library)
    `maven-publish`
}

android {
    namespace = "com.easy.billing"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        minSdk = 21
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    implementation(libs.google.play.billing.ktx)
    implementation(libs.androidx.lifecycle.process)
    api(libs.kotlinx.coroutines.android)
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])
                val jitPackGroup = System.getenv("GROUP")
                val jitPackArtifact = System.getenv("ARTIFACT")
                groupId = if (jitPackGroup != null && jitPackArtifact != null) {
                    "$jitPackGroup.$jitPackArtifact"
                } else {
                    "com.easy.billing"
                }
                artifactId = "easy-google-billing"
                version = System.getenv("VERSION") ?: "1.0.0"
            }
        }
    }
}
