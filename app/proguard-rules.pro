# Velvet ProGuard / R8 rules (Milestone 1)
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep class com.velvet.core.model.** { *; }
-keep class com.velvet.core.stremio.** { *; }
