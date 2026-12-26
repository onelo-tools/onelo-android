# Applied by R8 in every app that uses the SDK (shipped in the AAR as proguard.txt).
#
# The SDK tells its own errors from the app's by the class name in the stack trace
# (errorOrigin() in OneloMonitor.kt), so its names must survive minification (#1901).
# The members are listed too: that keeps R8 from inlining SDK methods into app
# classes, which would drop the SDK's frame. Unused SDK code is still removed.
-keepnames class com.onelo.android.** { *; }
