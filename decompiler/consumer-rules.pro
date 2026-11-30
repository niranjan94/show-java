# JADX uses this compile-time annotation without publishing it as a runtime dependency.
-dontwarn org.jetbrains.annotations.ApiStatus$Internal

# JADX derives its API package from this class at runtime.
-keep,allowshrinking,allowoptimization class jadx.api.JadxDecompiler
