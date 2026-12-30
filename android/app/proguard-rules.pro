# JNA looks up JNI entry points, callback methods and @FieldOrder fields by name.
-keep class com.sun.jna.** { *; }
-keep interface uniffi.bk_core.** extends com.sun.jna.Library { *; }
-keep class uniffi.bk_core.** implements com.sun.jna.Callback { *; }
-keep class uniffi.bk_core.** extends com.sun.jna.Structure { *; }

# JNA's optional desktop window helpers are never used on Android.
-dontwarn java.awt.Component
-dontwarn java.awt.GraphicsEnvironment
-dontwarn java.awt.HeadlessException
-dontwarn java.awt.Window
