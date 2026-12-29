# Keep OpenVPN 3 SWIG JNI bindings and callbacks intact under R8/ProGuard
-keep class net.openvpn.ovpn3.** { *; }
-keepclassmembers class net.openvpn.ovpn3.** { *; }
