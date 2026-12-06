# Called from native code (android/src/main/cpp/uvc_stream.c) by name.
-keep class expo.modules.devicelink.UvcNative { *; }
-keep class expo.modules.devicelink.UvcCamera$FrameCallback {
  public void onNativeFrame(byte[]);
}
