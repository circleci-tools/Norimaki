package com.unhappychoice.norimaki.infrastructure.preference

import io.mockk.every
import io.mockk.mockk
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

internal fun generateAesKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

internal fun withAndroidKeyStore(loadKey: () -> SecretKey, test: () -> Unit) {
    val keyStore = mockk<KeyStoreSpi>()
    every { keyStore.engineLoad(null) } returns Unit
    every { keyStore.engineGetKey("circleci_api_token", null) } answers { loadKey() }
    val provider = object : Provider("AndroidKeyStore", 1.0, "Test Android Keystore") {
        init {
            putService(object : Service(this, "KeyStore", "AndroidKeyStore", keyStore.javaClass.name, null, null) {
                override fun newInstance(constructorParameter: Any?): Any = keyStore
            })
        }
    }
    check(Security.addProvider(provider) != -1)
    try {
        test()
    } finally {
        Security.removeProvider(provider.name)
    }
}
