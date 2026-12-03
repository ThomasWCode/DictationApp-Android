# Keep class and member names so stack traces in the app's log files are readable without a mapping file.
-dontobfuscate

# The accessibility service, activity and debug receiver are referenced from the manifest (kept by AAPT).
# kotlinx.serialization and OkHttp ship their own consumer rules.

# OpenTelemetry (pulled in by the Anthropic SDK) refers to AutoValue, an annotation not needed at runtime.
-dontwarn com.google.auto.value.AutoValue

# The SDK parses responses with Jackson and Kotlin reflection, which needs every model class and its metadata:
# without this R8 dropped Usage$ServiceTier and parsing a response failed on the phone (not in JVM tests).
-keep class com.anthropic.models.messages.* { *; }
-keep class com.anthropic.models.messages.*$* { *; }
# Java reflection types the SDK's JSON-schema generator names (structured outputs, unused here); absent on Android.
-dontwarn java.lang.reflect.AnnotatedParameterizedType
-dontwarn java.lang.reflect.AnnotatedType
