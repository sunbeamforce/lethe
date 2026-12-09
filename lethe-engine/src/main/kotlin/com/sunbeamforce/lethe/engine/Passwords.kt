// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Role passwords in the forms the server keeps them (`pg_authid.rolpassword`): `md5` + hash, or a SCRAM-SHA-256 verifier. */
internal object Passwords {
    private const val SCRAM = "SCRAM-SHA-256"
    private val b64 = Base64.getEncoder()
    private val rnd = SecureRandom()

    fun isHashed(p: String) = (p.startsWith("md5") && p.length == 35 && p.drop(3).all { it in "0123456789abcdef" }) || p.startsWith(SCRAM + "$")

    fun md5(password: String, user: String): String =
        "md5" + MessageDigest.getInstance("MD5").digest((password + user).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").also { it.init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    fun scram(password: String, salt: ByteArray = ByteArray(16).also { rnd.nextBytes(it) }, iterations: Int = 4096): String {
        val salted = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(password.toCharArray(), salt, iterations, 256)).encoded
        val clientKey = hmac(salted, "Client Key".toByteArray()); val storedKey = MessageDigest.getInstance("SHA-256").digest(clientKey); val serverKey = hmac(salted, "Server Key".toByteArray())
        return SCRAM + "$" + iterations + ":" + b64.encodeToString(salt) + "$" + b64.encodeToString(storedKey) + ":" + b64.encodeToString(serverKey)
    }

    /** What is stored for a password written in CREATE or ALTER ROLE, under `password_encryption` ([encryption]). An already hashed password is stored as written. */
    fun store(password: String, user: String, encryption: String): String =
        if (isHashed(password)) password else if (encryption.equals("md5", true)) md5(password, user) else scram(password)

    /** Does the clear-text [attempt] match the stored verifier of [user]? */
    fun matches(attempt: String, stored: String, user: String): Boolean {
        if (stored.startsWith("md5")) return md5(attempt, user) == stored
        if (!stored.startsWith(SCRAM + "$")) return false
        val rest = stored.substring(SCRAM.length + 1)
        val colon = rest.indexOf(':'); val dollar = rest.indexOf('$')
        if (colon < 0 || dollar < colon) return false
        return scram(attempt, Base64.getDecoder().decode(rest.substring(colon + 1, dollar)), rest.substring(0, colon).toInt()) == stored
    }
}
