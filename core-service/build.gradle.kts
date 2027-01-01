plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.hchen.superlyricx.service"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        minSdk = 30
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
        }
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    api(project(":core-kernel"))
    api(project(":core-network"))
    api(project(":core-audio"))
    api(project(":core-plugin"))
    compileOnly(libs.api)
    implementation(libs.service)
    implementation(libs.hooktool.kt)
    implementation(libs.hooktool.utils)
    implementation(libs.superlyricapi)
    implementation(libs.superlyricapi.legacy)
    implementation(libs.annotation)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.json)
    testImplementation(libs.api)
    testImplementation("org.mockito:mockito-core:5.18.0")
    testRuntimeOnly(libs.junit.platform.launcher)
}
