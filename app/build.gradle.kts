import com.android.build.api.artifact.SingleArtifact
import java.security.MessageDigest
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val uploadKey = rootProject.file("keystore.properties").takeIf { it.exists() }
    ?.let { f -> Properties().apply { f.inputStream().use(::load) } }

val tawcrootNdk = Regex("""(?m)^NDK_VERSION = "([^"]+)"""").find(rootProject.file("scripts/build-tawcroot.py").readText())!!.groupValues[1]

val sherpaAar = file("libs/sherpa-onnx.aar")

android {
    namespace = "dev.omalauncher"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    ndkVersion = tawcrootNdk

    defaultConfig {
        applicationId = "dev.omalauncher"
        minSdk = 29
        targetSdk = 37
        versionCode = 57
        versionName = "1.21.0"
        ndk { abiFilters += "arm64-v8a" }
    }

    buildFeatures { buildConfig = true }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    // Play's in-app updates library is closed source; F-Droid builds the foss flavor, without it.
    flavorDimensions += "store"
    productFlavors {
        create("foss") {
            dimension = "store"
            isDefault = true
        }
        create("play") { dimension = "store" }
    }

    externalNativeBuild {
        cmake { path = file("src/main/cpp/CMakeLists.txt") }
    }

    packaging {
        jniLibs {
            // Extract .so files to nativeLibraryDir: tawcroot is exec'd from there.
            useLegacyPackaging = true
        }
    }

    // Play's language splits would carry only the phone's language; settings can pick another (AppLanguage).
    bundle { language { enableSplit = false } }

    // android.util.Log and friends are no-ops in JVM tests instead of throwing.
    testOptions { unitTests.isReturnDefaultValues = true }

    signingConfigs {
        create("release") {
            uploadKey?.let {
                storeFile = rootProject.file(it.getProperty("storeFile"))
                storePassword = it.getProperty("storePassword")
                keyAlias = it.getProperty("keyAlias")
                keyPassword = it.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        // en-XA and ar-XB: text that stays plain English or left-to-right there isn't in res/ yet.
        debug { isPseudoLocalesEnabled = true }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-sherpa.pro", "proguard-reproducible.pro")
            signingConfig = signingConfigs.getByName(if (uploadKey != null) "release" else "debug")
        }
    }
}

tasks.withType<Test>().configureEach {
    inputs.dir("src/main/assets/widgets")
    inputs.dir("src/main/cpp")
    inputs.dir("src/main/assets")
    inputs.dir(rootProject.file("owl/src"))
    inputs.dir(rootProject.file("scripts"))
    inputs.dir(rootProject.file("tawcroot"))
    inputs.files(rootProject.file("build.gradle.kts"), rootProject.file("settings.gradle.kts"), rootProject.file("owl/build.gradle.kts"))
    inputs.files(rootProject.fileTree("store") { include("**/*.py") })
}

tasks.matching { it.name.matches(Regex("pre\\w*ReleaseBuild")) }.configureEach {
    val tawcroot = file("src/main/jniLibs/arm64-v8a/libtawcroot.so")
    doFirst { check(tawcroot.exists()) { "$tawcroot is missing; run python3 scripts/build-tawcroot.py" } }
}

// Gitignored libraries don't follow a pull. CI lints a debug build without any.
tasks.matching { it.name.matches(Regex("pre\\w*(Debug|Release)Build")) }.configureEach {
    val libs = file("src/main/jniLibs/arm64-v8a")
    val root = rootProject.projectDir
    val script = rootProject.file("scripts/build-tawcroot.py")
    val sources = rootProject.fileTree("tawcroot") { include("src/**", "include/**") }
    inputs.file(script)
    inputs.files(sources)
    doFirst {
        if (!File(libs, "libtawcroot.so").exists()) return@doFirst
        val digest = MessageDigest.getInstance("SHA-256")
        val files = sources.files.filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath to it }
        val ordered = files.sortedBy { it.first }
        for ((rel, file) in ordered) {
            digest.update(rel.toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(file.readBytes())
        }
        digest.update(script.readBytes())
        val now = digest.digest().joinToString("") { "%02x".format(it) }
        val built = File(libs, ".source").takeIf { it.isFile }?.readText()?.trim()
        check(built == now) { "$libs/libtawcroot.so was built from an older tawcroot source or build script; run python3 scripts/build-tawcroot.py" }
    }
}

tasks.matching { it.name.matches(Regex("pre\\w*(Debug|Release)Build")) }.configureEach {
    val vt = file("src/main/cpp/ghostty-vt")
    val script = rootProject.file("scripts/fetch-ghostty-vt.sh")
    inputs.file(script)
    doFirst {
        val built = File(vt, ".source").takeIf { it.isFile }?.readText()?.trim() ?: return@doFirst
        val now = MessageDigest.getInstance("SHA-256").digest(script.readBytes()).joinToString("") { "%02x".format(it) }
        check(built == now) { "$vt was built by an older scripts/fetch-ghostty-vt.sh; run it again" }
    }
}

tasks.matching { it.name.matches(Regex("pre\\w*(Debug|Release)Build")) }.configureEach {
    val script = rootProject.file("scripts/fetch-sherpa.sh")
    val aar = sherpaAar
    val source = File(aar.path + ".source")
    inputs.file(script)
    doFirst {
        check(aar.isFile) { "$aar is missing; run scripts/fetch-sherpa.sh" }
        if (!source.exists() && script.readLines().contains("SHERPA_TAG=v2.0.3")) {
            val sha = MessageDigest.getInstance("SHA-256").digest(aar.readBytes()).joinToString("") { "%02x".format(it) }
            check(sha == "4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50") {
                "Unexpected Sherpa-ONNX 2.0.3 AAR. Run scripts/fetch-sherpa.sh"
            }
            return@doFirst
        }
        val now = MessageDigest.getInstance("SHA-256").digest(script.readBytes()).joinToString("") { "%02x".format(it) }
        check(source.takeIf { it.isFile }?.readText()?.trim() == now) { "$aar was built by an older scripts/fetch-sherpa.sh; run it again" }
    }
}

abstract class CheckPlayPermissions : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val manifest: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val allowed: RegularFileProperty

    @get:OutputFile
    abstract val checked: RegularFileProperty

    @TaskAction
    fun check() {
        val declared =
            Regex("""<uses-permission(?:-sdk-23)?\s[^>]*?android:name="([^"]+)"""")
                .findAll(manifest.get().asFile.readText()).map { it.groupValues[1] }.toSortedSet()
        val listed = allowed.get().asFile.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toSortedSet()
        val added = declared - listed
        val gone = listed - declared
        check(added.isEmpty()) {
            "The play build asks for ${added.joinToString()}, which app/play-permissions.txt doesn't list. A permission Play " +
                "restricts goes in app/src/foss/AndroidManifest.xml, and the code checks context.declares(...) before using it. " +
                "Add it to play-permissions.txt only when Play allows it for this app."
        }
        check(gone.isEmpty()) { "The play build no longer asks for ${gone.joinToString()}: remove it from app/play-permissions.txt" }
        checked.get().asFile.writeText(declared.joinToString("\n", postfix = "\n"))
    }
}

androidComponents {
    onVariants(selector().withFlavor("store" to "play")) { variant ->
        val name = variant.name.replaceFirstChar(Char::uppercase)
        val checkPermissions =
            tasks.register<CheckPlayPermissions>("check${name}Permissions") {
                manifest.set(variant.artifacts.get(SingleArtifact.MERGED_MANIFEST))
                allowed.set(layout.projectDirectory.file("play-permissions.txt"))
                checked.set(layout.buildDirectory.file("intermediates/play-permissions/${variant.name}.txt"))
            }
        tasks.matching { it.name in setOf("assemble$name", "bundle$name", "lint$name") }.configureEach { dependsOn(checkPermissions) }
    }
}

composeCompiler {
    stabilityConfigurationFiles.add(rootProject.layout.projectDirectory.file("app/compose-stability.conf"))
}

dependencies {
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigationevent)
    implementation(libs.compose.runtime)
    implementation(libs.compose.foundation)
    implementation(libs.compose.ui)
    implementation(libs.commons.compress)
    implementation(libs.androidsvg)
    implementation(libs.zxing.core)
    implementation(project(":owl"))
    implementation(files(sherpaAar))
    "playImplementation"(libs.play.app.update)
    // Play's library brings fragment 1.0.0, too old for registerForActivityResult.
    "playImplementation"(libs.androidx.fragment)
    testImplementation(libs.junit)
    // android.jar only has stubs of org.json.
    testImplementation(libs.org.json)
}
