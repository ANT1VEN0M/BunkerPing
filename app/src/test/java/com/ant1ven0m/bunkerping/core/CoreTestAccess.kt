package com.ant1ven0m.bunkerping.core

/** Доступ к чистым функциям Core без Android-контекста для unit-тестов. */
object CoreTestAccess {
    fun defaultProfiles(): List<GameProfile> = Core.defaultProfiles()
}
