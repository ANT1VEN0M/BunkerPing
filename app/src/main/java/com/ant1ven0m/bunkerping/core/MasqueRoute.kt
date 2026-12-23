package com.ant1ven0m.bunkerping.core

/**
 * Способы достучаться до WARP через MASQUE в порядке попыток.
 * В сетях с блокировкой UDP основным является HTTP/2 поверх TCP 443.
 */
enum class MasqueRoute(val title: String, val http2: Boolean, val disguisedSni: Boolean) {
    /** TCP + HTTP/2 с TLS SNI популярного российского сайта. */
    HTTP2("HTTP/2", http2 = true, disguisedSni = true),

    /** TCP + HTTP/2 с официальным SNI: запасной путь, если маскировочный SNI заблокирован. */
    HTTP2_OFFICIAL("HTTP/2 (офиц.)", http2 = true, disguisedSni = false),

    /** QUIC + HTTP/3 как у официального клиента (SNI официальный). */
    HTTP3_PLAIN("HTTP/3 (офиц.)", http2 = false, disguisedSni = false),

    /** QUIC + HTTP/3 с маскировкой SNI под российский сайт. */
    HTTP3("HTTP/3 (маска)", http2 = false, disguisedSni = true),
}
