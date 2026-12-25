package com.ant1ven0m.bunkerping.core

/**
 * Пакеты игр и сервисов входа для раздельного туннеля.
 *
 * В режиме «Только выбранные приложения» одного пакета игры недостаточно:
 * Supercell ID, Google Play Services, Play Store и браузер (Custom Tabs)
 * тоже должны идти через VPN, иначе вход в игру не проходит.
 */
object GameRouting {
    /** Профили игр Supercell, которые блокируют IP России и Беларуси. */
    val SUPERCELL_PROFILES = setOf(
        "clashofclans", "clashroyale", "brawlstars",
        "squadbusters", "hayday", "boombeach", "supercellid",
    )

    /** Известные пакеты игр по идентификатору профиля. */
    val PROFILE_PACKAGES: Map<String, List<String>> = mapOf(
        "freefire" to listOf("com.dts.freefireth", "com.dts.freefiremax"),
        "pubgm" to listOf("com.tencent.ig", "com.pubg.imobile", "com.pubg.krmobile"),
        "bgmi" to listOf("com.pubg.imobile", "com.pubg.bgmi"),
        "mlbb" to listOf("com.mobile.legends"),
        "standoff" to listOf("com.axlebolt.standoff2"),
        "codm" to listOf("com.activision.callofduty.shooter"),
        "roblox" to listOf("com.roblox.client"),
        "brawlstars" to listOf("com.supercell.brawlstars"),
        "clashofclans" to listOf("com.supercell.clashofclans"),
        "clashroyale" to listOf("com.supercell.clashroyale"),
        "squadbusters" to listOf("com.supercell.squad"),
        "hayday" to listOf("com.supercell.hayday"),
        "boombeach" to listOf("com.supercell.boombeach"),
        "supercellid" to listOf("com.supercell.id"),
        "genshin" to listOf("com.miHoYo.GenshinImpact"),
        "fortnite" to listOf("com.epicgames.fortnite"),
        "wildrift" to listOf("com.riotgames.league.wildrift"),
        "arenaofvalor" to listOf("com.garena.game.kgth", "com.garena.game.kgvn"),
        "amongus" to listOf("com.innersloth.spacemafia"),
    )

    /** Сервисы, без которых не работает вход и покупки в играх. */
    val LOGIN_DEPENDENCIES = listOf(
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.android.vending",
        "com.android.chrome",
        "com.chrome.beta",
        "com.android.webview",
        "com.google.android.webview",
        "com.supercell.id",
        "com.yandex.browser",
        "org.mozilla.firefox",
        "com.opera.browser",
        "com.microsoft.emmx",
        "com.sec.android.app.sbrowser",
    )

    fun isSupercellProfile(profileId: String?): Boolean = profileId in SUPERCELL_PROFILES

    fun isGamePackage(packageName: String): Boolean =
        PROFILE_PACKAGES.values.any { packageName in it }

    /** Пакеты выбранной игры, установленные на устройстве. */
    fun installedGamePackages(profileId: String?, installed: Set<String>): Set<String> =
        PROFILE_PACKAGES[profileId].orEmpty().filter { it in installed }.toSet()

    /**
     * Для режима INCLUDE: если среди выбранных пакетов есть игра, добавляем
     * установленные сервисы входа. Сервисы добавляются только когда они реально
     * установлены, иначе VpnService.Builder отвергнет неизвестный пакет.
     */
    fun loginDependenciesFor(selected: Set<String>, installed: Set<String>): Set<String> {
        if (selected.none { isGamePackage(it) }) return emptySet()
        return LOGIN_DEPENDENCIES.filter { it in installed && it !in selected }.toSet()
    }
}
