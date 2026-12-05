package com.example

import com.example.data.security.SecretKeyProvider
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class TestAioTunnelApplication : AioTunnelApplication() {
    private val testKey: SecretKey by lazy {
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }

    override fun createSecretKeyProvider(): SecretKeyProvider = object : SecretKeyProvider {
        override fun getOrCreateSecretKey(): SecretKey = testKey
    }
}
