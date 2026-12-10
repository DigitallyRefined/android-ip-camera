# Project-specific R8 rules.
#
# AndroidX, CameraX, Lifecycle, Kotlin and kotlinx-coroutines all ship consumer
# ProGuard/R8 rules. Keeping their whole packages here (as the previous
# `-keep class androidx.** { *; }` rules did) disables shrinking, obfuscation
# and optimisation for the majority of the app's DEX code, which is exactly what
# Google Play reports as low DEX code optimisation. Trust the consumer rules and
# only keep the project-specific reflective entry points below.

# Kotlin metadata is read reflectively by libraries that inspect Kotlin classes
# (for example kotlinx.serialization and coroutine debugging tools).
-keep class kotlin.Metadata { *; }
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations, AnnotationDefault
-dontwarn kotlin.**

# Suppress warnings for optional annotations that are not bundled on Android.
-dontwarn javax.annotation.Nullable
-dontwarn javax.annotation.concurrent.GuardedBy

# ViewBinding: keep the generated binding entry points used by app code.
-keep class * implements androidx.viewbinding.ViewBinding {
    public static *** bind(android.view.View);
    public static *** inflate(android.view.LayoutInflater);
}

# Parcelable CREATOR fields are looked up reflectively by Parcel.
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}

# Keep Serializable compatibility members.
-keepclassmembers class * implements java.io.Serializable {
    static final long serialVersionUID;
    private static final java.io.ObjectStreamField[] serialPersistentFields;
    private void writeObject(java.io.ObjectOutputStream);
    private void readObject(java.io.ObjectInputStream);
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
}

# Native methods are resolved by their exact names from JNI.
-keepclasseswithmembernames class * {
    native <methods>;
}

# MediaPipe Tasks relies on protobuf-lite reflection for generated message fields and on
# JNI entry points. R8 removing or renaming those fields makes ObjectDetector.createFromOptions
# fail in release builds with errors such as "Field platform_ ... not found".
-keep class com.google.mediapipe.** { *; }
-keep class com.google.mediapipe.proto.** { *; }
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite { *; }
# MediaPipe's Graph static initializer uses Flogger caller inference. R8 inlining makes Flogger
# fail with "no caller found on the stack", so keep its implementation intact.
-keep class com.google.common.flogger.** { *; }
-dontwarn com.google.mediapipe.**
-dontwarn com.google.common.flogger.**

# JNI resolves this class and its methods by their exact names.
-keep class com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelNative { *; }

# Views and preferences inflated from XML are constructed by name.
-keepclasseswithmembers class * {
    public <init>(android.content.Context, android.util.AttributeSet);
}

-keepclasseswithmembers class * {
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# Custom preference widgets referenced by name in res/xml/preferences.xml.
-keep class com.github.digitallyrefined.androidipcamera.activities.SingleLineEditTextPreference { *; }
-keep class com.github.digitallyrefined.androidipcamera.activities.PasswordEditTextPreference { *; }
-keep class com.github.digitallyrefined.androidipcamera.activities.ReadOnlyEditTextPreference { *; }

# R8: avoid non-deterministic ServiceLoader optimizations
# https://f-droid.org/docs/Reproducible_Builds/#r8-optimizer
-keep class kotlinx.coroutines.CoroutineExceptionHandler
-keep class kotlinx.coroutines.internal.MainDispatcherFactory
