# Keep Xposed module entry point and hook classes intact for LSPosed.
-keep class com.hyper.poster.xposed.** { *; }
-keep class com.hyper.poster.ipc.** { *; }
-keep class io.github.libxposed.** { *; }
-dontwarn io.github.libxposed.**

# Keep hidden WallpaperService.Engine callbacks resolved by framework runtime.
-keepclassmembers class com.hyper.poster.wallpaper.HyperPosterWallpaperService$* {
    public boolean shouldZoomOutWallpaper();
    public void onAmbientModeChanged(boolean, long);
}
