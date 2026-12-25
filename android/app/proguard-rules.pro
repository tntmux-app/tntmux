# R8's rules for the app, beyond proguard-android-optimize.txt (which keeps native method names) and the rules its
# libraries ship. The code is open source, so names stay as they are: a stack trace names its classes and methods
# without a mapping file. R8 still renumbers lines, and names each source file by the mapping's id, so the build's
# mapping.txt and retrace recover those.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# termlib's Terminal.cpp looks these up by name when it loads: every TerminalCallbacks method, on the interface and
# on the implementation it calls them on, and the classes and constructors of the values it builds. Kotlin code never
# builds a ColorValue, so only a -keep, not a -keepclassmembers, keeps that class at all.
-keep interface org.connectbot.terminal.TerminalCallbacks { <methods>; }
-keepclassmembers class * implements org.connectbot.terminal.TerminalCallbacks { <methods>; }
-keep class org.connectbot.terminal.TermRect { <init>(int, int, int, int); }
-keep class org.connectbot.terminal.CursorPosition { <init>(int, int); }
-keep class org.connectbot.terminal.TerminalProperty$BoolValue { <init>(boolean); }
-keep class org.connectbot.terminal.TerminalProperty$IntValue { <init>(int); }
-keep class org.connectbot.terminal.TerminalProperty$ColorValue { <init>(int, int, int); }

# JNA reads itself by reflection, and ships no rules. Keeping its package hides none of the app's code.
-keep class com.sun.jna.** { *; }
-dontwarn java.awt.**

# JNA reads the generated bindings by reflection too: each Structure's fields, by its FieldOrder, and its
# constructors; each Callback's one method; and the native methods it registers. CallbackThreads.kt reads the
# callback tables' fields, which are Structures.
-keep class com.tntmux.ffi.** extends com.sun.jna.Structure { <fields>; <init>(...); }
-keep interface com.tntmux.ffi.** extends com.sun.jna.Callback { <methods>; }
-keepclassmembers class com.tntmux.ffi.** implements com.sun.jna.Callback { <methods>; }
-keepclasseswithmembers class com.tntmux.ffi.** { native <methods>; }
