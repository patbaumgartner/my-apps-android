import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Release signing credentials come from the environment (CI) or from a local,
// git-ignored keystore.properties file (see CONTRIBUTING.md, "Releases").
// Without either, the release build stays unsigned, which is fine for local
// development. Never commit the keystore or the passwords.
val keystoreProps = Properties().apply {
    val propsFile = rootProject.file("keystore.properties")
    if (propsFile.isFile) propsFile.inputStream().use(::load)
}

fun signingSecret(envName: String, propertyName: String): String? =
    System.getenv(envName)?.takeIf { it.isNotBlank() }
        ?: keystoreProps.getProperty(propertyName)?.takeIf { it.isNotBlank() }

val releaseKeystoreFile: String? = signingSecret("SR_KEYSTORE_FILE", "storeFile")

// Shown in Settings > About. CI can set GIT_COMMIT; local builds ask git, and builds without git omit it.
val gitCommit: String = providers.environmentVariable("GIT_COMMIT").orNull?.take(10)
    ?: runCatching {
        providers.exec {
            commandLine("git", "rev-parse", "--short=10", "HEAD")
            isIgnoreExitValue = true
        }.standardOutput.asText.get().trim()
    }.getOrDefault("")

fun String.asBuildConfigLiteral(): String = buildString {
    append('"')
    this@asBuildConfigLiteral.forEach { character ->
        append(
            when (character) {
                '\\' -> "\\\\"
                '"' -> "\\\""
                '\n' -> "\\n"
                '\r' -> "\\r"
                '\t' -> "\\t"
                else -> character
            },
        )
    }
    append('"')
}

android {
    namespace = "com.patbaumgartner.android.myapps"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "com.patbaumgartner.android.myapps"
        minSdk = 26
        targetSdk = 37
        // Overridable from the command line (-PversionCode=… -PversionName=…),
        // which the release workflow uses to stamp tag-based versions.
        versionCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 200
        versionName = (project.findProperty("versionName") as String?) ?: "0.2.0"
        buildConfigField("String", "GIT_COMMIT", gitCommit.asBuildConfigLiteral())
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (releaseKeystoreFile != null) {
            create("release") {
                storeFile = file(releaseKeystoreFile)
                storePassword = signingSecret("SR_KEYSTORE_PASSWORD", "storePassword")
                keyAlias = signingSecret("SR_KEY_ALIAS", "keyAlias")
                keyPassword = signingSecret("SR_KEY_PASSWORD", "keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // Reserved for future debug-only developer prefill; kept empty for now.
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Null (unsigned) when no signing credentials are configured.
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.robolectric)
    // Robolectric's transitive ASM predates the required JDK 27 runtime.
    testImplementation(libs.asm)

    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.espresso)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
