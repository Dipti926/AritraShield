package com.aritrashield.app.engine

/**
 * JNI bridge to the vendored native `hev-socks5-tunnel` library (MIT).
 *
 * Moves packets between the Android TUN file descriptor and our in-process
 * [LocalSocksServer] over loopback with lwIP userspace TCP/IP and full UDP relay.
 */
object TProxyService {
    init {
        System.loadLibrary("hev-socks5-tunnel")
    }

    @JvmStatic
    external fun TProxyStartService(configPath: String, fd: Int): Boolean

    @JvmStatic
    external fun TProxyStopService(): Boolean

    @JvmStatic
    external fun TProxyIsRunning(): Boolean

    @JvmStatic
    external fun TProxyGetStats(): LongArray
}
