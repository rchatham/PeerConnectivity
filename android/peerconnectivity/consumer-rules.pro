# BouncyCastle TLS looks up some classes reflectively; keep only the PSK path's crypto.
-keep class org.bouncycastle.tls.crypto.impl.bc.** { *; }
-dontwarn org.bouncycastle.**
