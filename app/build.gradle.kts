import org.gradle.api.GradleException
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile
import java.io.StringWriter
import javax.imageio.ImageIO
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Element

plugins {
    alias(libs.plugins.android.application)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
    }
}

// ---------------------------------------------------------------------------
// Modular package selection (-Pmodules=...)
// Base (always included): common + launcher + softsettings + carplay
// Optional modules: systemui, tv
// ---------------------------------------------------------------------------
val rawModulesProp = (project.findProperty("modules") as String?)?.trim()
val moduleTokens = if (rawModulesProp.isNullOrEmpty()) {
    listOf("all")
} else {
    rawModulesProp.split(',', '+', ' ')
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
}

var hasSystemUi = false
var hasTv = false

for (token in moduleTokens) {
    when (token) {
        "all", "full" -> {
            hasSystemUi = true
            hasTv = true
        }
        "desktop", "base" -> {
            // Core base (common + launcher + softsettings + carplay) is always included.
        }
        "systemui" -> hasSystemUi = true
        "tv" -> hasTv = true
        else -> throw GradleException(
            "Unknown module '$token' in -Pmodules=$rawModulesProp. " +
                "Supported tokens: all, full, desktop, base, systemui, tv"
        )
    }
}

val isFullBundle = hasSystemUi && hasTv
val moduleParts = buildList {
    add("desktop")
    if (hasSystemUi) add("systemui")
    if (hasTv) add("tv")
}
val moduleTag = if (isFullBundle) "full" else moduleParts.joinToString("-")
val moduleLabel = if (isFullBundle) "full" else moduleParts.joinToString("+")

val customAppId = (project.findProperty("appId") as String?)?.trim()?.takeIf { it.isNotEmpty() }
// -PoemHome=true ships the desktop under the factory launcher's own package name so it can be
// installed as an update of com.android.launcherWT (same platform certificate, higher versionCode)
// and therefore win HOME without fighting PackageManager preferences.
val oemHome = (project.findProperty("oemHome") as String?)?.trim()?.toBoolean() ?: false
val resolvedAppId = customAppId ?: when {
    oemHome -> "com.android.launcherWT"
    hasSystemUi -> "com.android.systemui"
    else -> "com.cardeck.launcher"
}

val hasExplicitSharedUserId = project.hasProperty("sharedUserId")
val explicitSharedUserId = (project.findProperty("sharedUserId") as String?)?.trim()
val expectedReleaseSharedUserId = when (resolvedAppId) {
    "com.android.systemui" -> "android.uid.systemui"
    "com.android.launcherWT" -> "android.uid.system"
    else -> ""
}
val releaseSharedUserId = if (hasExplicitSharedUserId) explicitSharedUserId.orEmpty() else expectedReleaseSharedUserId
val debugSharedUserId = if (hasExplicitSharedUserId) explicitSharedUserId.orEmpty() else "android.uid.systemui.avd"

abstract class ValidateReleaseIdentity : DefaultTask() {
    @get:Input
    abstract val conflict: Property<String>

    @TaskAction
    fun validate() {
        val message = conflict.get()
        if (message.isNotEmpty()) {
            throw GradleException(message)
        }
    }
}

val releaseIdentityConflict = when {
    oemHome && hasSystemUi ->
        "-PoemHome=true conflicts with SystemUI in -Pmodules=${rawModulesProp ?: "all"}"
    expectedReleaseSharedUserId.isNotEmpty() && releaseSharedUserId != expectedReleaseSharedUserId ->
        "Release applicationId $resolvedAppId requires sharedUserId " +
            "$expectedReleaseSharedUserId, got '$releaseSharedUserId'"
    else -> ""
}
val validateReleaseIdentity = tasks.register<ValidateReleaseIdentity>("validateReleaseIdentity") {
    conflict.set(releaseIdentityConflict)
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    dependsOn(validateReleaseIdentity)
}

val persistentProp = (project.findProperty("persistent") as String?)?.trim()?.lowercase()
val cardeckPersistent = when (persistentProp) {
    null, "" -> hasSystemUi
    "true", "1", "yes" -> true
    "false", "0", "no" -> false
    else -> throw GradleException("Invalid -Ppersistent=$persistentProp (expected true or false)")
}
// With SystemUI the provider shares the main process, whose name is the final applicationId; the
// debug build type appends ".avd", so it gets its own value below.
val configProviderProcess = if (hasSystemUi) resolvedAppId else ":config"
val debugConfigProviderProcess = if (hasSystemUi) "$resolvedAppId.avd" else ":config"

// Merge base + enabled module AndroidManifest fragments into a generated manifest file.
// The merge runs inside a per-variant task (not at configuration time) and the result is handed to
// AGP through variant.sources.manifests.addGeneratedManifestFile, so task wiring is automatic and a
// configuration-cache hit after `clean` still regenerates the manifest.
val manifestFragmentPaths = buildList {
    add("src/manifests/base/AndroidManifest.xml")
    if (oemHome) add("src/manifests/oemhome/AndroidManifest.xml")
    if (hasSystemUi) add("src/manifests/systemui/AndroidManifest.xml")
    if (hasTv) add("src/manifests/tv/AndroidManifest.xml")
}
val oemModeTag = if (oemHome) "-oem" else ""

abstract class GenerateCardeckManifest : DefaultTask() {
    /** Ordered: the first file is the base manifest, the rest are module fragments. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val fragments: ConfigurableFileCollection

    @get:OutputFile
    abstract val outputManifest: RegularFileProperty

    @TaskAction
    fun generate() {
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val androidNs = "http://schemas.android.com/apk/res/android"
        val fragmentFiles = fragments.files.toList()
        if (fragmentFiles.isEmpty()) throw GradleException("No CarDeck manifest fragments configured")

        fun nameOf(el: Element) = el.getAttributeNS(androidNs, "name").ifEmpty { el.getAttribute("android:name") }

        // DocumentBuilder.parse(File) honours the XML encoding declaration (UTF-8 labels).
        val baseDoc = dbf.newDocumentBuilder().parse(fragmentFiles.first())
        val baseManifest = baseDoc.documentElement
        // sharedUserId is contributed per build type by src/manifests/shareduid.
        baseManifest.removeAttributeNS(androidNs, "sharedUserId")
        val baseApp = baseManifest.getElementsByTagName("application").item(0) as Element

        fun collectNames(tag: String): MutableSet<String> {
            val names = mutableSetOf<String>()
            val nodes = baseManifest.getElementsByTagName(tag)
            for (i in 0 until nodes.length) names += nameOf(nodes.item(i) as Element)
            return names
        }
        val existingByTag = mapOf(
            "uses-permission" to collectNames("uses-permission"),
            // <permission> declarations live in the fragment that owns the guarded component
            // (e.g. recent.permission.PRELOAD in the systemui fragment).
            "permission" to collectNames("permission"),
        )

        for (fragFile in fragmentFiles.drop(1)) {
            val fragManifest = dbf.newDocumentBuilder().parse(fragFile).documentElement

            for ((tag, existing) in existingByTag) {
                val nodes = fragManifest.getElementsByTagName(tag)
                for (i in 0 until nodes.length) {
                    val el = nodes.item(i) as Element
                    val name = nameOf(el)
                    if (name.isNotEmpty() && existing.add(name)) {
                        baseManifest.insertBefore(baseDoc.importNode(el, true), baseApp)
                    }
                }
            }

            val fragApps = fragManifest.getElementsByTagName("application")
            if (fragApps.length > 0) {
                val children = (fragApps.item(0) as Element).childNodes
                for (i in 0 until children.length) {
                    val child = children.item(i)
                    if (child is Element) {
                        baseApp.appendChild(baseDoc.importNode(child, true))
                    }
                }
            }
        }

        val writer = StringWriter()
        TransformerFactory.newInstance().newTransformer().apply {
            setOutputProperty(OutputKeys.INDENT, "yes")
            setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "4")
            transform(DOMSource(baseDoc), StreamResult(writer))
        }
        val out = outputManifest.get().asFile
        out.parentFile.mkdirs()
        out.writeText(writer.toString(), Charsets.UTF_8)
    }
}

// Static (checked-in) build-type overlay that only contributes android:sharedUserId.
val sharedUidManifest = file("src/manifests/shareduid/AndroidManifest.xml")

val releaseKeystorePath = (project.findProperty("keystorePath") as String?)?.trim()?.takeIf { it.isNotEmpty() }
    ?: System.getenv("CarDeck_KEYSTORE")?.trim()?.takeIf { it.isNotEmpty() }
    ?: "../signing/platform.jks"
val releaseKeystoreFile = file(releaseKeystorePath)
val hasReleaseKeystore = releaseKeystoreFile.isFile

val appVersionCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 20000001
val appVersionName = (project.findProperty("versionName") as String?)?.trim()?.takeIf { it.isNotEmpty() } ?: "2.0.1"

android {
    namespace = "com.android.systemui"
    compileSdk {
        version = release(37)
    }

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = resolvedAppId
        minSdk = 19
        targetSdk = 19
        versionCode = appVersionCode
        versionName = appVersionName
        buildConfigField("boolean", "HAS_SYSTEMUI", hasSystemUi.toString())
        buildConfigField("boolean", "HAS_TV", hasTv.toString())
        buildConfigField("String", "CarDeck_MODULES", "\"$moduleLabel\"")

        manifestPlaceholders["cardeckPersistent"] = cardeckPersistent.toString()
        manifestPlaceholders["configProviderProcess"] = configProviderProcess

        ndk {
            abiFilters += "armeabi-v7a"
        }

    }

    sourceSets {
        if (debugSharedUserId.isNotEmpty()) {
            getByName("debug").manifest.srcFile(sharedUidManifest)
        }
        if (releaseSharedUserId.isNotEmpty()) {
            getByName("release").manifest.srcFile(sharedUidManifest)
        }
        getByName("main") {
            // Empty placeholder; the merged CarDeck manifest is added per variant by
            // generate<Variant>CardeckManifest (see androidComponents below).
            manifest.srcFile("src/manifests/stub/AndroidManifest.xml")

            res.directories.clear()
            if (hasSystemUi) res.directories.add("../systemui/res")
            res.directories.add("../launcher/res")
            if (hasTv) res.directories.add("../tv/res")

            // Experimental offline-MFi identity (assets/offline-mfi/{identity.pk8,certificate.p7b}).
            // DiPlayBootstrap stages it out of the APK on first connect if present locally.
            assets.directories.add("../carplay/common/src/main/assets")
            // Bundled modern CA roots (assets/cacerts/{ca-bundle.pem,ca-bundle.manifest.json})
            // shared by LegacyTls/Net runtime fallback and RootCertManager system updater.
            assets.directories.add("../common/assets")

            java.directories.clear()
            java.directories.add("../common/src")
            java.directories.add("../launcher/src")
            java.directories.add("../softsettings/src")
            java.directories.add("../carplay/src")
            if (hasSystemUi) java.directories.add("../systemui/src")
            if (hasTv) java.directories.add("../tv/src")
        }

        getByName("test") {
            if (hasSystemUi) java.directories.add("src/test-systemui/java")
            if (hasTv) java.directories.add("src/test-tv/java")
        }
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = (project.findProperty("keystorePassword") as String?)
                    ?: System.getenv("CarDeck_KEYSTORE_PASSWORD")
                    ?: "android"
                keyAlias = (project.findProperty("keyAlias") as String?)
                    ?: System.getenv("CarDeck_KEY_ALIAS")
                    ?: "platform"
                keyPassword = (project.findProperty("keyPassword") as String?)
                    ?: System.getenv("CarDeck_KEY_PASSWORD")
                    ?: "android"
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".avd"
            versionNameSuffix = "-avd"
            // The complete desktop + SystemUI + TV + CarPlay graph exceeds the Dalvik 64K
            // method-reference limit before R8 removes unused library code. Keep debug single-dex
            // so the AVD artifact exercises the same packaging constraint as the head unit.
            isMinifyEnabled = true
            // Resource shrinking (safe mode); dynamic getIdentifier() targets are pinned in
            // launcher/res/raw/cardeck_keep.xml.
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // The SystemUI build hosts ConfigProvider in the main process, which is named after the
            // suffixed debug applicationId.
            manifestPlaceholders["configProviderProcess"] = debugConfigProviderProcess
            // AVD preview: a data-less shared uid, so the normal debug package installs on any
            // emulator; use -PsharedUserId=android.uid.system when re-signing with the platform key,
            // or -PsharedUserId= to omit sharedUserId completely.
            if (debugSharedUserId.isNotEmpty()) {
                manifestPlaceholders["sharedUserId"] = debugSharedUserId
            }
            // Opt-in (-PavdX86): also package x86 libs so Conscrypt (TLS 1.2 + GCM) loads on the
            // x86 API 19 AVD. Default / release builds stay armeabi-v7a only.
            if (project.hasProperty("avdX86")) {
                ndk {
                    abiFilters += "x86"
                }
            }
        }
        release {
            if (releaseSharedUserId.isNotEmpty()) {
                manifestPlaceholders["sharedUserId"] = releaseSharedUserId
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    packaging {
        jniLibs {
            // Keep legacy extraction so Android 4.4.2 (API 19) unpacks libconscrypt_jni.so
            // cleanly into nativeLibraryDir and System.loadLibrary works.
            useLegacyPackaging = true
        }
        resources {
            excludes += listOf(
                // BouncyCastle Picnic (post-quantum) LowMC constant tables, ~1.2 MB. Nothing in the
                // tree uses org.bouncycastle.pqc; only EC/X.509/SHA JCA + lightweight AEAD/X25519.
                "/org/bouncycastle/pqc/**",
                // PKIXCertPathReviewer message bundles (legacy org.bouncycastle.x509 API, unused).
                "/org/bouncycastle/x509/CertPathReviewerMessages*.properties",
                // Kotlin builtins / module metadata: only kotlin-reflect reads these (not shipped).
                "/kotlin/**",
                "/META-INF/*.kotlin_module",
            )
        }
    }

    androidResources {
        // Default (unqualified) resources are always kept. Locales the project actually ships
        // translations for: zh-rCN/zh-rHK/zh-rTW (systemui, launcher), ar/es/ru/uk (carplay).
        // Drops the 80+ library locales.
        localeFilters += listOf("en", "zh", "zh-rCN", "zh-rHK", "zh-rTW", "ar", "es", "ru", "uk")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    lint {
        disable += "ExpiredTargetSdkVersion"
        // Legacy OEM KitKat SystemUI resources under systemui/res
        disable += "MissingDefaultResource"
        disable += "ExtraTranslation"
        disable += "NotSibling"
    }
}

// Generate lossless, unscaled crops once for all variants.
abstract class GenerateTpmsArtwork : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val references: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputRes: DirectoryProperty

    @TaskAction
    fun generate() {
        val dest = outputRes.dir("drawable-nodpi").get().asFile
        dest.mkdirs()
        for (file in references) {
            val name = file.nameWithoutExtension.removeSuffix("_reference")
            // Coordinates match CarOutlineView's reference mask.
            val (x, y, width, height) = when (name) {
                "tpms_car_classic" -> listOf(270, 247, 338, 139)
                "tpms_car_sport" -> listOf(264, 185, 285, 147)
                "tpms_car_simple" -> listOf(249, 216, 399, 135)
                else -> error("Unexpected TPMS image: $file")
            }
            val image = ImageIO.read(file)
            check(image.width == 2412 && image.height == 978) { "Unexpected size for $file" }
            check(ImageIO.write(image.getSubimage(x, y, width, height), "png", dest.resolve("$name.png")))
        }
    }
}

val generateTpmsArtwork = tasks.register<GenerateTpmsArtwork>("generateTpmsArtwork") {
    references.from(listOf("classic", "sport", "simple").map {
        layout.projectDirectory.file("../launcher/res/drawable-nodpi/tpms_car_${it}_reference.jpg")
    })
    outputRes.set(layout.buildDirectory.dir("generated/tpmsArtwork/res"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.res?.addGeneratedSourceDirectory(generateTpmsArtwork, GenerateTpmsArtwork::outputRes)
        val taskName = "generate" + variant.name.replaceFirstChar { it.uppercase() } + "CardeckManifest"
        val generateManifest = tasks.register<GenerateCardeckManifest>(taskName) {
            fragments.from(manifestFragmentPaths.map { layout.projectDirectory.file(it) })
            outputManifest.convention(
                layout.buildDirectory.file(
                    "generated/cardeckManifest/$moduleTag$oemModeTag/${variant.name}/AndroidManifest.xml"
                )
            )
        }
        variant.sources.manifests.addGeneratedManifestFile(
            generateManifest,
            GenerateCardeckManifest::outputManifest,
        )
    }
}

dependencies {
    implementation(project(":carplay-common"))
    if (hasSystemUi) {
        // Hidden framework shapes (android.view.InputChannel / InputEventReceiver) for the global
        // three-finger monitor. Compile-only: never packaged, the device's boot classpath wins.
        compileOnly(files("../systemui/libs/framework-hiddenapi-stub.jar"))
    }
    // common/src/com/android/systemui/net: TLS 1.2 on API 19 head units (CarDeck port).
    implementation("org.conscrypt:conscrypt-android:2.5.2")
    implementation("com.squareup.okhttp3:okhttp-urlconnection:3.12.13")
    testImplementation(libs.junit)
    testImplementation("org.robolectric:robolectric:4.17")
}

tasks.withType<KotlinJvmCompile>().configureEach {
    compilerOptions.jvmTarget.set(JvmTarget.JVM_1_8)
}
