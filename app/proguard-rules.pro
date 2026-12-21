# Keep Netty classes and metadata
-keep class io.netty.** { *; }
-dontwarn io.netty.**

# Keep Bouncy Castle cryptography classes
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**

# Keep HAP-Java and JmDNS
-keep class io.github.hapjava.** { *; }
-keep class javax.jmdns.** { *; }
-dontwarn io.github.hapjava.**
-dontwarn javax.jmdns.**
-dontwarn javax.annotation.**
-dontwarn org.slf4j.**
