import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

android {
    namespace = "id.pribadi.akun"
    compileSdk = 36

    defaultConfig {
        applicationId = "id.pribadi.akun"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    androidResources {
        localeFilters += listOf("en", "in")
    }

    // Optional android/keystore.properties: storeFile, storePassword, keyAlias, keyPassword.
    // Anyone can sign with the public debug key, so releases meant to be kept need a private one.
    val keystoreProps = Properties().apply {
        val f = rootProject.file("keystore.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release") ?: run {
                logger.warn("AKUN: no android/keystore.properties, the release APK is signed with the debug key.")
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = false
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/*.kotlin_module",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                "META-INF/versions/**",
                "kotlin/**"
            )
        }
    }

    lint {
        abortOnError = true
        error += setOf("ContentDescription")
        disable += setOf("GradleDependency", "NewerVersionAvailable")
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.fragment:fragment-ktx:1.8.6")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("androidx.dynamicanimation:dynamicanimation:1.0.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.work:work-testing:2.10.0")
}

tasks.register("verifyHallmarkTokens") {
    group = "verification"
    description = "Enforces Hallmark v2.0.0 & Apple HIG static anti-slop gates (HMK-STATIC-01) and dependency exclusions."
    doLast {
        val violations = mutableListOf<String>()
        val resDir = file("src/main/res")
        val ktDir = file("src/main/kotlin")

        val pureBlackWhiteRegex = Regex("""(?i)(?<![0-9a-f])#(000000|ffffff|000|fff)(?![0-9a-f])""")
        val rawHexRegex = Regex("""(?i)#[0-9a-f]{3,8}""")
        val allCapsRegex = Regex("""android:textAllCaps\s*=\s*"true"""")
        val gradientRegex = Regex("""<gradient\b""")
        val italicTagRegex = Regex("""<i>""")
        val emojiRegex = Regex("""[\x{1F300}-\x{1FAFF}\x{2600}-\x{27BF}]""")
        val hypeRegex = Regex("""(?i)\b(seamless|robust|empower|unleash|supercharge|streamline|next-gen|world-class|effortless|oops)\b""")
        val middleDotChainRegex = Regex("""·.*·""")
        val emEnDashRegex = Regex("""[—–]""")
        val gluedArrowRegex = Regex("""(->|→)""")

        resDir.walkTopDown().filter { it.isFile && it.extension == "xml" }.forEach { f ->
            val rel = f.relativeTo(projectDir).path.replace('\\', '/')
            val text = f.readText()
            if (pureBlackWhiteRegex.containsMatchIn(text)) {
                violations += "[Gate 7a/7b] Pure #000/#FFF forbidden in $rel"
            }
            if (f.name != "tokens.xml" && f.parentFile.name != "drawable" && rawHexRegex.containsMatchIn(text)) {
                violations += "[Gate 48] Hardcoded hex literal outside tokens.xml in $rel"
            }
            if (allCapsRegex.containsMatchIn(text)) {
                violations += "[Gate 67] android:textAllCaps=\"true\" forbidden in $rel"
            }
            if (gradientRegex.containsMatchIn(text)) {
                violations += "[Gate 2a] <gradient> drawable forbidden in $rel"
            }
            if (italicTagRegex.containsMatchIn(text)) {
                violations += "[Gate 38i] Inline <i> tag forbidden in $rel"
            }
            if (emojiRegex.containsMatchIn(text)) {
                violations += "[Gate 30a] Emoji codepoint forbidden in $rel"
            }
            if (f.name == "strings.xml") {
                val strippedComments = text.replace(Regex("<!--[\\s\\S]*?-->"), "")
                if (hypeRegex.containsMatchIn(strippedComments)) {
                    violations += "[Gate 19] AI-slop hype buzzword found in $rel"
                }
                if (middleDotChainRegex.containsMatchIn(strippedComments)) {
                    violations += "[Gate 63] Multi middle-dot chain found in $rel"
                }
                if (emEnDashRegex.containsMatchIn(strippedComments)) {
                    violations += "[Gate 19] Em/en dash found in UI copy $rel"
                }
                if (gluedArrowRegex.containsMatchIn(strippedComments)) {
                    violations += "[Gate 63] Arrow glyph found in UI strings $rel"
                }
            }
        }

        ktDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
            val rel = f.relativeTo(projectDir).path.replace('\\', '/')
            val text = f.readText()
            if (pureBlackWhiteRegex.containsMatchIn(text)) {
                violations += "[Gate 7a/7b] Pure #000/#FFF literal in $rel"
            }
            if (text.contains("LayoutTransition(")) {
                violations += "[Gate 10a] LayoutTransition bounds animation forbidden in $rel"
            }
            if (text.contains("Toast.makeText")) {
                violations += "[Gate 16] Toast.makeText forbidden in UI code $rel"
            }
            if (emojiRegex.containsMatchIn(text)) {
                violations += "[Gate 30a] Emoji codepoint forbidden in $rel"
            }
        }

        // Verify forbidden dependencies are absent from releaseRuntimeClasspath
        val forbiddenDeps = listOf(
            "com.google.android.material",
            "androidx.compose",
            "androidx.constraintlayout",
            "net.java.dev.jna",
            "androidx.security:security-crypto"
        )
        val runtimeConfig = configurations.getByName("releaseRuntimeClasspath")
        runtimeConfig.resolvedConfiguration.resolvedArtifacts.forEach { art ->
            val id = "${art.moduleVersion.id.group}:${art.moduleVersion.id.name}"
            forbiddenDeps.forEach { bad ->
                if (id.startsWith(bad)) {
                    violations += "[Footprint Gate] Forbidden dependency on release classpath: $id"
                }
            }
        }

        if (violations.isNotEmpty()) {
            throw GradleException("Hallmark / Apple HIG static verification failed:\n" + violations.joinToString("\n"))
        } else {
            println("verifyHallmarkTokens: PASS (0 violations across res/, kotlin/, and releaseRuntimeClasspath)")
        }
    }
}
