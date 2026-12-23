package com.arceusvault.keel.data

import com.arceusvault.keel.core.network.RpcException
import com.arceusvault.keel.core.network.Scram
import com.arceusvault.keel.domain.CertTrust
import com.arceusvault.keel.domain.ConnectionMode
import com.arceusvault.keel.domain.ServerProfile
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class ConnectorTest {
    private val connector = Connector(Json)
    private val secret = "aB3dE5gH7jK9mN1pQ3sT5vW7yZ9bC1eF3hJ5kL7nP9rS1uV3xY5zA7cE9gI1kM3o"
    private val key = "7-$secret"
    private val profile = ServerProfile("nas.lan", 443, ConnectionMode.SECURE, CertTrust.CaVerified, "truenas_admin", 7)

    // What TrueNAS 25.10 offers: no SCRAM.
    private val v25 = listOf("API_KEY_PLAIN", "TOKEN_PLAIN", "PASSWORD_PLAIN")
    private val v26 = v25 + "SCRAM"

    private fun JsonArray.loginData() = this[0] as JsonObject
    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull

    /** A server that offers [mechanisms] and accepts plain key logins, reporting [version]. */
    private fun plainServer(mechanisms: List<String>, version: String?) = FakeRpc { method, params ->
        when (method) {
            "auth.mechanism_choices" -> JsonArray(mechanisms.map { JsonPrimitive(it) })
            "auth.login_ex" -> buildJsonObject { put("response_type", "SUCCESS") }
            "system.version_short" -> version?.let { JsonPrimitive(it) } ?: throw RpcException(13, "EACCES", "no")
            else -> error("unexpected $method $params")
        }
    }

    /** A SCRAM server that knows [secret] for API key 7, computing its proofs like middlewared does. */
    private fun scramServer(): FakeRpc {
        val salt = "WHk3Li9RejNMbTlwUnQyVw=="
        val iterations = 50_000
        val keys = Scram.deriveKeys(secret.toCharArray(), salt, iterations)
        var clientFirstBare = ""
        var serverFirst = ""
        return FakeRpc { method, params ->
            when (method) {
                "auth.mechanism_choices" -> JsonArray(v26.map { JsonPrimitive(it) })
                "auth.login_ex" -> {
                    val data = params.loginData()
                    assertEquals("SCRAM", data.str("mechanism"))
                    val rfc = data.str("rfc_str")!!
                    if (data.str("scram_type") == "CLIENT_FIRST_MESSAGE") {
                        clientFirstBare = rfc.removePrefix("n,,")
                        val nonce = clientFirstBare.substringAfter("r=")
                        serverFirst = "r=${nonce}c2VydmVy,s=$salt,i=$iterations"
                        scram(serverFirst)
                    } else {
                        val auth = "$clientFirstBare,$serverFirst,${rfc.substringBefore(",p=")}"
                        val mac = Mac.getInstance("HmacSHA512").apply { init(SecretKeySpec(keys.serverKey, "HmacSHA512")) }
                        scram("v=" + Base64.getEncoder().encodeToString(mac.doFinal(auth.toByteArray())))
                    }
                }
                else -> error("unexpected $method")
            }
        }
    }

    private fun scram(rfc: String): JsonElement = buildJsonObject {
        put("response_type", "SCRAM_RESPONSE")
        put("rfc_str", rfc)
    }

    private fun FakeRpc.loginMechanisms() = calls.filter { it.first == "auth.login_ex" }.map { it.second.loginData().str("mechanism") }

    @Test
    fun `25_10 server logs in with the plain key and stores it`() = runBlocking {
        val rpc = plainServer(v25, "25.10.8")
        val auth = connector.authenticate(rpc, "truenas_admin", 7, KeyMaterial.Plain(key))
        val sent = rpc.calls.first { it.first == "auth.login_ex" }.second.loginData()
        assertEquals("API_KEY_PLAIN", sent.str("mechanism"))
        assertEquals("truenas_admin", sent.str("username"))
        assertEquals(key, sent.str("api_key"))
        assertEquals(ApiLevel.V25_10, auth.level)
        assertFalse(auth.upgraded)
        assertEquals(key, (auth.secret as StoredSecret.Plain).key)
    }

    @Test
    fun `server older than 25_10 is rejected with its version`() {
        val rpc = plainServer(v25 + "OTP_TOKEN", "25.04.2.6")
        val e = assertThrows(LoginException::class.java) {
            runBlocking { connector.authenticate(rpc, "truenas_admin", 7, KeyMaterial.Plain(key)) }
        }
        assertEquals("${Connector.TOO_OLD} This server runs 25.04.2.6.", e.message)
    }

    @Test
    fun `server with neither SCRAM nor plain keys is too old`() {
        val rpc = plainServer(listOf("PASSWORD_PLAIN"), null)
        val e = assertThrows(LoginException::class.java) {
            runBlocking { connector.authenticate(rpc, "truenas_admin", 7, KeyMaterial.Plain(key)) }
        }
        assertEquals(Connector.TOO_OLD, e.message)
    }

    @Test
    fun `SCRAM server never receives the key`() = runBlocking {
        val rpc = scramServer()
        val auth = connector.authenticate(rpc, "truenas_admin", 7, KeyMaterial.Derived(Scram.deriveKeys(secret.toCharArray(), "WHk3Li9RejNMbTlwUnQyVw==", 50_000)))
        assertEquals(listOf("SCRAM", "SCRAM"), rpc.loginMechanisms())
        assertEquals(ApiLevel.MODERN, auth.level)
        assertFalse(auth.upgraded)
    }

    @Test
    fun `stored plain key on an upgraded server switches to SCRAM and is replaced`() = runBlocking {
        val rpc = scramServer()
        val auth = connector.authenticate(rpc, "truenas_admin", 7, KeyMaterial.Plain(key))
        // The plain mechanism is never used once SCRAM is offered.
        assertEquals(listOf("SCRAM", "SCRAM"), rpc.loginMechanisms())
        assertTrue(auth.upgraded)
        val derived = (auth.secret as StoredSecret.Derived).keys
        val expected = Scram.deriveKeys(secret.toCharArray(), "WHk3Li9RejNMbTlwUnQyVw==", 50_000)
        assertArrayEquals(expected.clientKey, derived.clientKey)

        val before = vaultContents(profile, StoredSecret.Plain(key))
        val after = upgradedEntry(before, auth.secret)
        assertNull(after.apiKey)
        assertEquals(Base64.getEncoder().encodeToString(expected.serverKey), after.serverKey)
        assertTrue(after.keyMaterial() is KeyMaterial.Derived)
    }

    @Test
    fun `an upgrade can't store a plain key`() {
        assertThrows(IllegalArgumentException::class.java) {
            upgradedEntry(vaultContents(profile, StoredSecret.Plain(key)), StoredSecret.Plain(key))
        }
    }

    @Test
    fun `entries hold a raw key or derived keys, never both`() {
        val plain = vaultContents(profile, StoredSecret.Plain(key))
        assertEquals(key, plain.apiKey)
        assertEquals("", plain.clientKey)
        assertEquals("", plain.serverKey)
        assertTrue(plain.keyMaterial() is KeyMaterial.Plain)

        val derived = vaultContents(profile, StoredSecret.Derived(Scram.DerivedKeys("c2FsdA==", 500_000, ByteArray(64), ByteArray(64))))
        assertNull(derived.apiKey)
        assertTrue(derived.keyMaterial() is KeyMaterial.Derived)
    }

    @Test
    fun `old servers' validation error becomes the version message`() {
        val rpc = FakeRpc { method, _ ->
            when (method) {
                "auth.mechanism_choices" -> throw RpcException(22, "EINVAL", "nope")
                else -> throw RpcException(
                    22, "EINVAL",
                    "[EINVAL] login_data.AuthApiKeyPlain.mechanism: Input should be <AuthMech.API_KEY_PLAIN: 'API_KEY_PLAIN'>",
                )
            }
        }
        val e = assertThrows(LoginException::class.java) {
            runBlocking { connector.authenticate(rpc, "truenas_admin", 7, KeyMaterial.Plain(key)) }
        }
        assertEquals(Connector.TOO_OLD, e.message)
    }

    @Test
    fun `25_10 whose mechanism query fails before login falls back to the plain key`() = runBlocking {
        // Real 25.10.x: mechanism_choices reads credentials that don't exist yet, and the SCRAM model is unknown.
        val rpc = FakeRpc { method, params ->
            when (method) {
                "auth.mechanism_choices" -> throw RpcException(14, "EFAULT", "'NoneType' object has no attribute 'may_create_auth_token'")
                "auth.login_ex" -> when (params.loginData().str("mechanism")) {
                    "API_KEY_PLAIN" -> buildJsonObject { put("response_type", "SUCCESS") }
                    else -> throw RpcException(22, "EINVAL", "[EINVAL] login_data.AuthApiKeyPlain.mechanism: Input should be 'API_KEY_PLAIN'")
                }
                "system.version_short" -> JsonPrimitive("25.10.8")
                else -> error("unexpected $method")
            }
        }
        val auth = connector.authenticate(rpc, "truenas_admin", 7, KeyMaterial.Plain(key))
        assertEquals(listOf("SCRAM", "API_KEY_PLAIN"), rpc.loginMechanisms())
        assertEquals(ApiLevel.V25_10, auth.level)
        assertEquals(key, (auth.secret as StoredSecret.Plain).key)
    }

    @Test
    fun `failed mechanism query is an empty set`() = runBlocking {
        assertEquals(emptySet<String>(), connector.mechanisms(FakeRpc { _, _ -> throw RpcException(22, "EINVAL", "nope") }))
    }

    @Test
    fun `api level from version strings`() {
        assertEquals(ApiLevel.V25_10, ApiLevel.of("25.10.8"))
        assertEquals(ApiLevel.V25_10, ApiLevel.of("25.10.0.1"))
        assertEquals(ApiLevel.V25_10, ApiLevel.of("TrueNAS-SCALE-25.10.1"))
        assertEquals(ApiLevel.MODERN, ApiLevel.of("26.0.0-BETA.1"))
        assertEquals(ApiLevel.MODERN, ApiLevel.of("27.0.0-RC.1"))
        assertNull(ApiLevel.of("25.04.2.6"))
        assertNull(ApiLevel.of("24.10.2.4"))
        // Unknown counts as the only supported non-SCRAM release.
        assertEquals(ApiLevel.V25_10, ApiLevel.of(null))
        assertEquals(ApiLevel.V25_10, ApiLevel.of("garbage"))
    }
}
