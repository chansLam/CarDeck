# Keep symbol names readable for /sdcard/CarDeck/boot.log crash traces, JNI bindings,
# and KitKat field diagnostics while still letting R8 strip unused library bloat.
-dontobfuscate

# CarDeck application, SystemUI, Launcher, SoftSettings, and CarPlay host/shared classes.
# Keep D8/R8 lambda synthetics too: Dalvik reports NoClassDefFoundError for
# AirPlayCrypto$$ExternalSyntheticLambda* when the class initializer still references one
# that shrinking dropped.
# The generated R classes are excluded: nothing reads them reflectively (dynamic lookups go
# through Resources.getIdentifier against the resource table), and keeping every R field would
# both waste DEX field ids and make the resource shrinker treat every resource as referenced.
-keep class !com.android.systemui.R,!com.android.systemui.R$*,!com.android.systemui.**.R,!com.android.systemui.**.R$*,com.android.systemui.** { *; }
-keep class !com.android.systemui.R,!com.android.systemui.R$*,!com.android.systemui.**.R,!com.android.systemui.**.R$*,com.android.systemui.**$* { *; }

# Vendor / OEM AIDL, Parcelable, CAN, Bluetooth, and statistics classes
-keep class com.anwsdk.** { *; }
-keep class com.hsae.** { *; }
-keep class com.autopai.** { *; }
-keep class com.wt.** { *; }
-keep class com.incall.** { *; }

# Embedded JNI terminal and mDNS libraries
-keep class jackpal.androidterm.** { *; }
-keep class javax.jmdns.** { *; }

# Conscrypt native TLS 1.2 provider (JNI callbacks from libconscrypt_jni.so)
-keep class org.conscrypt.** { *; }

# BouncyCastle: keep ONLY the JCA provider classes resolved via reflection by
# LocalMfiAuthenticationClient (EC KeyFactory, NONEwithECDSA Signature, X.509/PKCS7
# CertificateFactory). Direct lightweight crypto calls in AirPlayCrypto (ChaCha20Poly1305,
# Ed25519, X25519, SHA512, HKDF) are traced statically by R8, allowing unused BC packages
# (such as org.bouncycastle.pqc.* with 1000+ post-quantum classes) to be stripped.
-keep class org.bouncycastle.jce.provider.BouncyCastleProvider { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.EC { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.EC$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.ec.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.X509 { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.X509$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.x509.** { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA1 { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA1$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA256 { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA256$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.config.** { *; }
-keep class org.bouncycastle.jcajce.provider.util.** { *; }
-keep class org.bouncycastle.asn1.x9.** { *; }
-keep class org.bouncycastle.asn1.sec.** { *; }
-keep class org.bouncycastle.asn1.pkcs.** { *; }
-keep class org.bouncycastle.asn1.x509.** { *; }
-keep class org.bouncycastle.jce.spec.** { *; }

# Preserve all JNI native methods and descriptors
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Preserve Parcelable CREATOR fields
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}

# Preserve custom View constructors inflated from XML
-keepclassmembers class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# Optional / desktop / hidden framework classes referenced by third-party libraries
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.slf4j.**
-dontwarn javax.jmdns.**
-dontwarn java.lang.invoke.**
-dontwarn javax.naming.**
-dontwarn javax.management.**
-dontwarn sun.misc.**
-dontwarn dalvik.system.**
