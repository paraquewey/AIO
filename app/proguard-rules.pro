# Keep JSch cryptographic algorithm classes loaded dynamically via Class.forName
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
-dontwarn org.ietf.jgss.**

# Keep kotlinx.serialization serializers while allowing R8 to obfuscate CatalogCryptoEngine and internals
-keepattributes *Annotation*, InnerClasses, Signature
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.example.**$$serializer { *; }
-keepclassmembers @kotlinx.serialization.Serializable class com.example.** { *** Companion; }
-keepclasseswithmembers @kotlinx.serialization.Serializable class com.example.** { kotlinx.serialization.KSerializer serializer(...); }

# Keep DataStore Protobuf runtime classes
-keep class androidx.datastore.preferences.protobuf.** { *; }
-dontwarn androidx.datastore.preferences.protobuf.**

# Keep Room database & DAO generated implementations
-keep class * extends androidx.room.RoomDatabase
-dontwarn androidx.room.**

# Keep WorkManager worker constructor invoked via reflection
-keep class com.example.data.remote.CatalogSyncWorker { <init>(android.content.Context, androidx.work.WorkerParameters); }

# Keep type-safe Navigation Compose route types
-keep class com.example.presentation.navigation.** { *; }

# OkHttp optional platform warnings
-dontwarn okio.**
-dontwarn okhttp3.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Keep heiher/hev-socks5-tunnel JNI entrypoints under R8
-keep class hev.htproxy.** { *; }
-dontwarn hev.htproxy.**
