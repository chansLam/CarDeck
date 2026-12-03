import org.gradle.api.GradleException
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile
import java.io.StringReader
import java.io.StringWriter
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Element
import org.xml.sax.InputSource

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
val resolvedAppId = customAppId ?: if (hasSystemUi) "com.android.systemui" else "com.cardeck.launcher"

val hasExplicitSharedUserId = project.hasProperty("sharedUserId")
val explicitSharedUserId = (project.findProperty("sharedUserId") as String?)?.trim()
val omitSharedUserId = hasExplicitSharedUserId && explicitSharedUserId.isNullOrEmpty()
val releaseSharedUserId = if (hasExplicitSharedUserId) explicitSharedUserId.orEmpty() else "android.uid.system"
val debugSharedUserId = if (hasExplicitSharedUserId) explicitSharedUserId.orEmpty() else "android.uid.systemui.avd"

val persistentProp = (project.findProperty("persistent") as String?)?.trim()?.lowercase()
val cardeckPersistent = when (persistentProp) {
    null, "" -> hasSystemUi
    "true", "1", "yes" -> true
    "false", "0", "no" -> false
    else -> throw GradleException("Invalid -Ppersistent=$persistentProp (expected true or false)")
}
val configProviderProcess = if (hasSystemUi) resolvedAppId else ":config"

// Merge base + enabled module AndroidManifest fragments into a generated manifest file.
// Reading via providers.fileContents keeps Gradle configuration-cache inputs tracked accurately.
val manifestFragmentPaths = buildList {
    add("src/manifests/base/AndroidManifest.xml")
    if (hasSystemUi) add("src/manifests/systemui/AndroidManifest.xml")
    if (hasTv) add("src/manifests/tv/AndroidManifest.xml")
}

val uidModeTag = if (omitSharedUserId) "nouid" else "uid"
val generatedManifestFile = layout.buildDirectory
    .file("generated/cardeckManifest/$moduleTag-$uidModeTag/AndroidManifest.xml")
    .get()
    .asFile

run {
    val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
    val androidNs = "http://schemas.android.com/apk/res/android"

    fun parseXml(path: String) = dbf.newDocumentBuilder().parse(
        InputSource(StringReader(providers.fileContents(layout.projectDirectory.file(path)).asText.get()))
    )

    val baseDoc = parseXml(manifestFragmentPaths.first())
    val baseManifest = baseDoc.documentElement
    if (omitSharedUserId) {
        baseManifest.removeAttributeNS(androidNs, "sharedUserId")
        baseManifest.removeAttribute("android:sharedUserId")
    }
    val baseApp = baseManifest.getElementsByTagName("application").item(0) as Element

    val existingPermissions = mutableSetOf<String>()
    val basePermNodes = baseManifest.getElementsByTagName("uses-permission")
    for (i in 0 until basePermNodes.length) {
        val el = basePermNodes.item(i) as Element
        existingPermissions += el.getAttributeNS(androidNs, "name")
            .ifEmpty { el.getAttribute("android:name") }
    }

    for (fragPath in manifestFragmentPaths.drop(1)) {
        val fragDoc = parseXml(fragPath)
        val fragManifest = fragDoc.documentElement

        val permNodes = fragManifest.getElementsByTagName("uses-permission")
        for (i in 0 until permNodes.length) {
            val el = permNodes.item(i) as Element
            val permName = el.getAttributeNS(androidNs, "name")
                .ifEmpty { el.getAttribute("android:name") }
            if (permName.isNotEmpty() && existingPermissions.add(permName)) {
                baseManifest.insertBefore(baseDoc.importNode(el, true), baseApp)
            }
        }

        val fragApps = fragManifest.getElementsByTagName("application")
        if (fragApps.length > 0) {
            val fragApp = fragApps.item(0) as Element
            val children = fragApp.childNodes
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
    val mergedText = writer.toString()
    generatedManifestFile.parentFile.mkdirs()
    if (!generatedManifestFile.isFile || generatedManifestFile.readText(Charsets.UTF_8) != mergedText) {
        generatedManifestFile.writeText(mergedText, Charsets.UTF_8)
    }
}

val releaseKeystorePath = (project.findProperty("keystorePath") as String?)?.trim()?.takeIf { it.isNotEmpty() }
    ?: System.getenv("CarDeck_KEYSTORE")?.trim()?.takeIf { it.isNotEmpty() }
    ?: "../signing/platform.jks"
val releaseKeystoreFile = file(releaseKeystorePath)
val hasReleaseKeystore = releaseKeystoreFile.isFile

val appVersionCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
val appVersionName = (project.findProperty("versionName") as String?)?.trim()?.takeIf { it.isNotEmpty() } ?: "0.1.0"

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
        // The car runs a 4.4-era platform, so the shipping build stays at 19; a phone / tablet
        // preview can pass -PtargetSdk=23 so the OS stops nagging about the legacy SDK level.
        targetSdk = (project.findProperty("targetSdk") as String?)?.toInt() ?: 19
        versionCode = appVersionCode
        versionName = appVersionName
        buildConfigField("boolean", "HAS_SYSTEMUI", hasSystemUi.toString())
        buildConfigField("boolean", "HAS_TV", hasTv.toString())
        buildConfigField("String", "CarDeck_MODULES", "\"$moduleLabel\"")

        if (!omitSharedUserId) {
            manifestPlaceholders["sharedUserId"] = releaseSharedUserId
        }
        manifestPlaceholders["cardeckPersistent"] = cardeckPersistent.toString()
        manifestPlaceholders["configProviderProcess"] = configProviderProcess

        ndk {
            abiFilters += "armeabi-v7a"
        }

    }

    sourceSets {
        getByName("main") {
            manifest.srcFile(generatedManifestFile)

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
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // AVD preview: a data-less shared uid, so the normal debug package installs on any
            // emulator; use -PsharedUserId=android.uid.system when re-signing with the platform key,
            // or -PsharedUserId= to omit sharedUserId completely.
            if (!omitSharedUserId) {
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
            isMinifyEnabled = true
            isShrinkResources = false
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
