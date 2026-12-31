import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.metalava)
    alias(libs.plugins.mavenPublish)
}

group = providers.gradleProperty("GROUP").get()
version = providers.gradleProperty("VERSION_NAME").getOrElse("0.1.0")

mavenPublishing {
    coordinates(group.toString(), "appactor-ui", version.toString())
    pom {
        name.set("AppActor UI")
        description.set("Native Jetpack Compose renderer for verified AppActor screens and placements.")
    }
}

android {
    namespace = "com.appactor.ui"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        compose = true
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            if (System.getenv("GITHUB_ACTIONS") == "true") {
                it.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
            }
            it.forkEvery = 1
            it.jvmArgs("-Xmx1g", "-XX:+UseParallelGC", "-XX:+TieredCompilation", "-XX:TieredStopAtLevel=1")
            it.testLogging {
                events("passed", "skipped", "failed")
            }
        }
    }
}

metalava {
    filename.set("api.txt")
    arguments.addAll(
        listOf(
            "--hide", "ReferencesHidden",
            "--hide-annotation", "androidx.annotation.RestrictTo",
        ),
    )
    excludedSourceSets.setFrom(
        listOf(
            "src/test",
            "src/androidTest",
        ),
    )
}

tasks.withType<KotlinCompilationTask<*>>().configureEach {
    if (!name.contains("UnitTest") && !name.contains("AndroidTest")) {
        compilerOptions.freeCompilerArgs.add("-Xexplicit-api=strict")
    }
}

tasks.register("apiDump") {
    group = "verification"
    description = "Generates the checked-in public API signature for the release variant."
    dependsOn("metalavaGenerateSignatureRelease")
}

tasks.register("apiCheck") {
    group = "verification"
    description = "Verifies the public API against the checked-in release signature."
    dependsOn("metalavaCheckCompatibilityRelease")
}

dependencies {
    api(project(":appactor-android"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation(libs.androidx.material3)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    testImplementation(libs.junit)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.tink.android)
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
