# Keep only the public API surface and Kotlin metadata for callers.
# All private members and internal classes (XzBlockTzIndex, DecodedBlock, etc.)
# will be shrunk and obfuscated by R8.

-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations
-keep class kotlin.Metadata { *; }

-keep public class com.tzlookup.TimezoneFinder {
    public <init>(...);
    public <methods>;
}

-keep public class com.tzlookup.DstTransitionInfo {
    public <init>(...);
    public <methods>;
}

-keep public class com.tzlookup.DstTriggerEvent {
    public <init>(...);
    public <methods>;
}

-keep public class com.tzlookup.TimezoneSuggestion {
    public <init>(...);
    public <methods>;
}

-dontwarn org.tukaani.xz.**
-dontwarn kotlinx.coroutines.**
