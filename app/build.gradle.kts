plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ccvvv.autosubhubclient"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.ccvvv.autosubhubclient.newapp"
        minSdk = 26
        targetSdk = 35
        versionCode = 14
        versionName = "0.2.5"

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf("OSGI-INF/l10n/plugin.properties")
            pickFirsts += setOf("META-INF/DEPENDENCIES")
        }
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
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
    }
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    var passedCount = 0
    var failedCount = 0
    var skippedCount = 0
    val failedCases = mutableListOf<String>()
    addTestListener(object : org.gradle.api.tasks.testing.TestListener {
        override fun beforeSuite(suite: org.gradle.api.tasks.testing.TestDescriptor) {}
        override fun beforeTest(test: org.gradle.api.tasks.testing.TestDescriptor) {}
        override fun afterTest(test: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) {
            when (result.resultType) {
                org.gradle.api.tasks.testing.TestResult.ResultType.SUCCESS -> passedCount++
                org.gradle.api.tasks.testing.TestResult.ResultType.FAILURE -> {
                    failedCount++
                    failedCases.add("${test.className}.${test.name}: ${result.exception?.message}")
                }
                org.gradle.api.tasks.testing.TestResult.ResultType.SKIPPED -> skippedCount++
            }
        }
        override fun afterSuite(suite: org.gradle.api.tasks.testing.TestDescriptor, result: org.gradle.api.tasks.testing.TestResult) {
            if (suite.parent == null) {
                logger.lifecycle("Unit test summary: passed=$passedCount failed=$failedCount skipped=$skippedCount")
                failedCases.forEach { logger.lifecycle("FAILED: $it") }
            }
        }
    })
    testLogging {
        // Make test discovery and every individual outcome visible in Actions logs.
        events("started", "passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
        showCauses = true
        showStackTraces = true
    }

    afterTest { descriptor, result ->
        logger.lifecycle(
            "TEST CASE ${result.resultType}: ${descriptor.className}.${descriptor.name}"
        )
        if (result.resultType == org.gradle.api.tasks.testing.TestResult.ResultType.FAILURE) {
            result.exceptions.forEach { failure ->
                logger.error(
                    "TEST FAILURE: ${descriptor.className}.${descriptor.name}",
                    failure
                )
            }
        }
    }

    afterSuite { descriptor, result ->
        if (descriptor.parent == null) {
            logger.lifecycle(
                "TEST SUITE SUMMARY: ${result.resultType}; " +
                    "passed=${result.successfulTestCount}, " +
                    "failed=${result.failedTestCount}, " +
                    "skipped=${result.skippedTestCount}, " +
                    "total=${result.testCount}"
            )
        }
    }
}

dependencies {
    implementation("org.eclipse.jgit:org.eclipse.jgit:7.2.0.202503040940-r")
    implementation("org.eclipse.jgit:org.eclipse.jgit.ssh.apache:7.2.0.202503040940-r")
    implementation("org.yaml:snakeyaml:2.4")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    implementation("com.google.code.gson:gson:2.11.0")
}
