package ru.muratoptimizer.smartdns.dpi

object DpiProtocol {
    const val VPN_PROXY_HOST = "127.0.0.1"
    const val VPN_PROXY_PORT = 1080
    const val LOCAL_SMARTDNS_PORT = 1053

    const val MSG_START = 1
    const val MSG_STOP = 2
    const val MSG_STARTED = 10
    const val MSG_FAILED = 11
    const val MSG_EXITED = 12

    const val KEY_ARGS = "args"
    const val KEY_HOST = "host"
    const val KEY_PORT = "port"
    const val KEY_DNS_PORT = "dns_port"
    const val KEY_BLOCK_QUIC = "block_quic"
    const val KEY_TUN_FD = "tun_fd"
    const val KEY_MTU = "mtu"
    const val KEY_ERROR = "error"
}

object DpiNativeBridge {
    init {
        System.loadLibrary("byedpi")
    }

    @JvmStatic
    external fun nativeConfigureRouting(dnsRedirectPort: Int, blockQuic: Boolean)

    @JvmStatic
    external fun nativeRunByeDpi(args: Array<String>): Int

    @JvmStatic
    external fun nativeStopByeDpi()

    @JvmStatic
    external fun nativeStartHevTunnel(libPath: String, yamlConfig: String, tunFd: Int): Int

    @JvmStatic
    external fun nativeStopHevTunnel()
}
