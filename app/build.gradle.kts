plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.androidx.room)
    alias(libs.plugins.detekt)
    alias(libs.plugins.ktlint)
}

android {
    namespace = "com.synapse.wa"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.synapse.wa"
        minSdk = 33
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    flavorDimensions += "network"
    productFlavors {
        create("localOffline") {
            dimension = "network"
            isDefault = true
            buildConfigField("boolean", "CLOUD_OPT_IN_AVAILABLE", "false")
        }
        create("cloudOptIn") {
            dimension = "network"
            applicationIdSuffix = ".cloud"
            buildConfigField("boolean", "CLOUD_OPT_IN_AVAILABLE", "true")
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Personal/sideload signing falls back to debug config when no local keystore is provided.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/versions/*/OSGI-INF/MANIFEST.MF"
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
            all {
                it.systemProperty("java.net.preferIPv4Stack", "true")
            }
        }
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkDependencies = false
        disable += setOf("ObsoleteLintCustomCheck", "GradleDependency", "NewerVersionAvailable")
    }
}

room {
    schemaDirectory("$projectDir/schemas")
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(files("$rootDir/config/detekt/detekt.yml"))
    parallel = true
}

ktlint {
    android.set(true)
    ignoreFailures.set(false)
    reporters {
        reporter(org.jlleitschuh.gradle.ktlint.reporter.ReporterType.PLAIN)
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xannotation-default-target=param-property")
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.profileinstaller)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.foundation)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.hilt.navigation.compose)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.sqlcipher.android)
    implementation(libs.bouncycastle.prov)
    implementation(libs.google.litertlm.android)
    implementation(libs.mediapipe.tasks.text)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.timber)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.truth)
    testImplementation(libs.mockk)
    testImplementation(libs.turbine)
    testImplementation(libs.robolectric)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.test.core.ktx)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.androidx.arch.core.testing)
    testImplementation(libs.androidx.room.testing)
    testImplementation(libs.androidx.work.testing)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.uiautomator)
    androidTestImplementation(libs.androidx.room.testing)
    androidTestImplementation(libs.androidx.work.testing)
    androidTestImplementation(libs.truth)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}

tasks.register("forbiddenCryptoCheck") {
    group = "verification"
    description =
        "Fails build if forbidden crypto primitives appear in production source sets."

    val sourceDirs =
        listOf(
            file("src/main/java"),
            file("src/main/kotlin"),
            file("src/localOffline/java"),
            file("src/localOffline/kotlin"),
            file("src/cloudOptIn/java"),
            file("src/cloudOptIn/kotlin"),
        )

    doLast {
        val commentBlockRegex = Regex("/\\*.*?\\*/", setOf(RegexOption.DOT_MATCHES_ALL))
        val lineCommentRegex = Regex("//.*$")
        val rsaPattern =
            "\\b(KeyPairGenerator|KeyFactory|Cipher|Signature|KeyGenerator)\\.getInstance" +
                "\\s*\\(\\s*\"[^\"]*RSA[^\"]*\"|\"[^\"]*RSA/ECB|\"[^\"]*RSA/None|" +
                "KeyProperties\\.KEY_ALGORITHM_RSA"
        val ecbPattern =
            "\\bCipher\\.getInstance\\s*\\(\\s*\"[^\"]*/ECB/[^\"]*\"|KeyProperties\\.BLOCK_MODE_ECB"
        val weakPattern =
            "\\b(MessageDigest|Mac|SecretKeyFactory|Cipher|Signature)\\.getInstance" +
                "\\s*\\(\\s*\"[^\"]*(MD5|SHA-?1|DES|DESede|RC4)[^\"]*\"|" +
                "KeyProperties\\.DIGEST_(MD5|SHA1)"
        val keySpecPattern =
            "\\bSecretKeySpec\\s*\\(\\s*(?:\"[^\"]+\"\\.(?:toByteArray|encodeToByteArray)|" +
                "byteArrayOf\\s*\\()"
        val rules =
            listOf(
                "RSA primitive" to Regex(rsaPattern, RegexOption.IGNORE_CASE),
                "ECB mode" to Regex(ecbPattern, RegexOption.IGNORE_CASE),
                "MD5 / SHA-1 / DES / RC4" to Regex(weakPattern, RegexOption.IGNORE_CASE),
                "java.util.Random" to Regex("""\bjava\.util\.Random\b"""),
                "kotlin.random.Random in security-sensitive packages" to
                    Regex("""\bkotlin\.random\.Random\b"""),
                "Hardcoded secret key literal" to Regex(keySpecPattern),
            )
        val sensitivePathMarkers = listOf("/crypto/", "/security/", "/prefs/", "/domain/")

        val violations = mutableListOf<String>()
        sourceDirs.filter { it.exists() }.forEach { dir ->
            fileTree(dir) {
                include("**/*.kt", "**/*.java")
            }.forEach { srcFile ->
                val rawText = srcFile.readText()
                val stripped = rawText.replace(commentBlockRegex, "")
                val pathStr = srcFile.absolutePath.replace('\\', '/')
                stripped.lines().forEachIndexed { idx, line ->
                    val codeOnly = line.replace(lineCommentRegex, "")
                    rules.forEach { (label, regex) ->
                        if (label.startsWith("kotlin.random.Random") &&
                            sensitivePathMarkers.none { pathStr.contains(it) }
                        ) {
                            return@forEach
                        }
                        if (regex.containsMatchIn(codeOnly)) {
                            violations +=
                                "${srcFile.relativeTo(projectDir)}:${idx + 1} [$label]: " +
                                codeOnly.trim()
                        }
                    }
                }
            }
        }
        if (violations.isNotEmpty()) {
            throw GradleException(
                "Forbidden cryptographic primitive(s) detected:\n" + violations.joinToString("\n"),
            )
        }
        logger.lifecycle("forbiddenCryptoCheck passed: 0 forbidden primitives in production source sets.")
    }
}

tasks.named("check") {
    dependsOn("forbiddenCryptoCheck")
}
