# R8 / ProGuard keep rules for DHOOTA One
# Retain line numbers for truthful crash diagnostics (no PII included in stack frames).
-keepattributes SourceFile,LineNumberTable

# Room databases, DAOs, and entities (schema versions 1-4 under app/schemas/)
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class com.example.persistence.** { *; }
-keep @androidx.room.Dao interface com.example.persistence.** { *; }
-dontwarn androidx.room.paging.**

# Google Play Services Nearby Connections (P2P_CLUSTER)
-keep class com.google.android.gms.nearby.** { *; }
-keep interface com.google.android.gms.nearby.** { *; }
-dontwarn com.google.android.gms.nearby.**

# Kotlin coroutines & security/cryptographic protocol models
-keepclassmembers class kotlinx.coroutines.internal.** { *; }
-keepclassmembers enum com.example.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keep class com.example.core.DhootaMessage { *; }
-keep class com.example.security.ProtectedEmergencyPayload { *; }
