# Keep Hilt, Room, WorkManager, and Accessibility/Notification services intact under R8
-keep class com.synapse.wa.service.** { *; }
-keep class com.synapse.wa.data.db.** { *; }
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-keepclassmembers class * {
    @androidx.room.* <fields>;
    @androidx.room.* <methods>;
}
-keepclassmembers class * extends androidx.work.CoroutineWorker {
    public <init>(...);
}
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}
# Preserve Kotlin metadata & safety gate signatures
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep class com.synapse.wa.domain.safety.** { *; }

# Strip verbose debug Timber logs in release if needed while keeping PII tree intact
-assumenosideeffects class timber.log.Timber {
    public static void v(...);
}

# SQLCipher for Android (JNI & SupportOpenHelperFactory)
-keep class net.zetetic.** { *; }
-dontwarn net.zetetic.**

# AndroidX Biometric
-keep class androidx.biometric.** { *; }

# Google AI Edge LiteRT-LM & MediaPipe Tasks Text
-keep class com.google.ai.edge.litertlm.** { *; }
-dontwarn com.google.ai.edge.litertlm.**
-keep class com.google.mediapipe.tasks.** { *; }
-dontwarn com.google.mediapipe.tasks.**

# Style Twin Room entities & enums
-keep class com.synapse.wa.styletwin.data.db.** { *; }

# Bouncy Castle PQC (ML-KEM, ML-DSA), X25519, Ed25519, Argon2id, HKDF, and XChaCha20-Poly1305
# BC 1.87 places NIST PQC classes under org.bouncycastle.crypto.{generators,kems,params,signers}
-keep class org.bouncycastle.crypto.generators.ML* { *; }
-keep class org.bouncycastle.crypto.kems.** { *; }
-keep class org.bouncycastle.crypto.params.** { *; }
-keep class org.bouncycastle.crypto.signers.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.mlkem.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.mldsa.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.edec.** { *; }
-keep class org.bouncycastle.jcajce.interfaces.MLKEM* { *; }
-keep class org.bouncycastle.jcajce.interfaces.MLDSA* { *; }
-keep class org.bouncycastle.jcajce.spec.MLKEM* { *; }
-keep class org.bouncycastle.jcajce.spec.MLDSA* { *; }
-keep class org.bouncycastle.crypto.generators.Argon2BytesGenerator** { *; }
-keep class org.bouncycastle.crypto.generators.HKDFBytesGenerator { *; }
-keep class org.bouncycastle.crypto.generators.X25519KeyPairGenerator { *; }
-keep class org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator { *; }
-keep class org.bouncycastle.crypto.agreement.X25519Agreement { *; }
-keep class org.bouncycastle.crypto.signers.Ed25519Signer** { *; }
-keep class org.bouncycastle.crypto.engines.ChaChaEngine { *; }
-keep class org.bouncycastle.crypto.engines.ChaCha7539Engine { *; }
-keep class org.bouncycastle.crypto.modes.ChaCha20Poly1305** { *; }
-keep class org.bouncycastle.crypto.modes.GCMBlockCipher { *; }
-keep class org.bouncycastle.jce.provider.BouncyCastleProvider { *; }
-keep class com.synapse.wa.crypto.** { *; }
-dontwarn org.bouncycastle.**
