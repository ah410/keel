package com.arceusvault.keel.data

import com.arceusvault.keel.core.network.JsonRpcClient
import com.arceusvault.keel.core.network.RpcChannel
import com.arceusvault.keel.core.network.RawApiKey
import com.arceusvault.keel.core.network.RpcException
import com.arceusvault.keel.core.network.Scram
import com.arceusvault.keel.core.network.trustedHttp
import com.arceusvault.keel.domain.CertTrust
import com.arceusvault.keel.domain.ConnectionMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

open class LoginException(message: String) : Exception(message)

/** The server doesn't know the login mechanism Keel sent. */
internal class MechanismUnsupportedException : LoginException(Connector.TOO_OLD)

/** What the phone holds to log in with. */
sealed interface KeyMaterial {
    /** The key the user just pasted. The caller wipes it after login. */
    class Raw(val key: RawApiKey) : KeyMaterial

    /** Stored SCRAM keys (TrueNAS 26+). */
    class Derived(val keys: Scram.DerivedKeys) : KeyMaterial

    /** A stored `id-secret` key, kept only for servers without SCRAM (TrueNAS 25.10). */
    class Plain(val key: String) : KeyMaterial
}

/** What a successful login says should be stored for next time. */
sealed interface StoredSecret {
    class Derived(val keys: Scram.DerivedKeys) : StoredSecret
    class Plain(val key: String) : StoredSecret
}

class LoginResult(
    val rpc: JsonRpcClient,
    val secret: StoredSecret,
    val roles: Roles,
    val user: JsonObject?,
    val level: ApiLevel,
    /**
     * A stored plain key just logged in with SCRAM because the server was upgraded. The caller must
     * replace the stored key with [secret] before using the session, so the raw key doesn't stay on disk.
     */
    val upgraded: Boolean = false,
) {
    val fullAdmin: Boolean get() = roles.fullAdmin
}

/** The parts of a login that don't depend on a real socket, so they can be tested against [FakeRpc]. */
internal class Auth(val secret: StoredSecret, val user: JsonObject?, val level: ApiLevel, val upgraded: Boolean)

class Connector(private val json: Json) {

    /** Opens the socket. Throws UntrustedCertificateException when a trust decision is needed. */
    suspend fun open(url: String, trust: CertTrust?, mode: ConnectionMode): JsonRpcClient = withContext(Dispatchers.IO) {
        JsonRpcClient(trustedHttp(trust, privateOnly = mode == ConnectionMode.SECURE), url, json).also { it.connect() }
    }

    suspend fun login(rpc: JsonRpcClient, username: String, apiKeyId: Long, material: KeyMaterial): LoginResult {
        try {
            val auth = authenticate(rpc, username, apiKeyId, material)
            return LoginResult(rpc, auth.secret, Roles(rolesOf(auth.user), roleIncludes(rpc)), auth.user, auth.level, auth.upgraded)
        } catch (e: Throwable) {
            rpc.close()
            throw if (e is Scram.ScramException) LoginException(e.message ?: "Login failed") else e
        }
    }

    /**
     * SCRAM whenever the server offers it (TrueNAS 26+): the key never crosses the wire. TrueNAS 25.10
     * only has API_KEY_PLAIN, which sends the key inside the TLS connection; Keel never uses plain ws.
     */
    internal suspend fun authenticate(rpc: RpcChannel, username: String, apiKeyId: Long, material: KeyMaterial): Auth {
        val mechanisms = mechanisms(rpc)
        // An empty list means the question failed; SCRAM is then the safe attempt, as before 25.10 support.
        if ("SCRAM" in mechanisms || mechanisms.isEmpty()) {
            try {
                val (keys, user) = scram(rpc, username, apiKeyId, material)
                return Auth(StoredSecret.Derived(keys), user, ApiLevel.MODERN, upgraded = material is KeyMaterial.Plain)
            } catch (e: MechanismUnsupportedException) {
                // 25.10's mechanism_choices fails before login, so SCRAM is tried blind; fall back to the plain key.
                if (mechanisms.isNotEmpty()) throw e
            }
        } else if ("API_KEY_PLAIN" !in mechanisms) {
            throw LoginException(TOO_OLD)
        }
        val key = when (material) {
            is KeyMaterial.Raw -> "${material.key.id}-${String(material.key.secret)}"
            is KeyMaterial.Plain -> material.key
            // Only stored for servers that had SCRAM; this one doesn't, so it was downgraded.
            is KeyMaterial.Derived -> throw LoginException("This server no longer supports SCRAM login. Remove it and add it again.")
        }
        val resp = loginEx(
            rpc, "SUCCESS",
            buildJsonObject {
                put("mechanism", "API_KEY_PLAIN")
                put("username", username)
                put("api_key", key)
            },
        )
        val version = runCatching { (rpc.call("system.version_short") as? JsonPrimitive)?.contentOrNull }
            .getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it else null }
        val level = ApiLevel.of(version) ?: throw LoginException("$TOO_OLD This server runs $version.")
        return Auth(StoredSecret.Plain(key), resp["user_info"] as? JsonObject, level, upgraded = false)
    }

    private suspend fun scram(rpc: RpcChannel, username: String, apiKeyId: Long, material: KeyMaterial): Pair<Scram.DerivedKeys, JsonObject?> {
        val session = Scram.start(username, apiKeyId)
        val first = loginEx(rpc, "SCRAM_RESPONSE", scramData("CLIENT_FIRST_MESSAGE", session.clientFirst))
        val serverFirst = Scram.parseServerFirst(session, first.rfc())
        val keys = when (material) {
            is KeyMaterial.Derived -> material.keys
            is KeyMaterial.Raw -> derive(material.key, serverFirst)
            is KeyMaterial.Plain -> {
                val raw = RawApiKey.parse(material.key) ?: throw LoginException("The stored API key is damaged. Remove the server and add it again.")
                try { derive(raw, serverFirst) } finally { raw.wipe() }
            }
        }
        val clientFinal = Scram.clientFinal(session, serverFirst, keys)
        val final = loginEx(rpc, "SCRAM_RESPONSE", scramData("CLIENT_FINAL_MESSAGE", clientFinal.message))
        Scram.verifyServerFinal(clientFinal, final.rfc())
        return keys to final["user_info"] as? JsonObject
    }

    private suspend fun derive(key: RawApiKey, serverFirst: Scram.ServerFirst) = withContext(Dispatchers.Default) {
        Scram.deriveKeys(key.secret, serverFirst.salt, serverFirst.iterations)
    }

    private fun scramData(type: String, rfc: String) = buildJsonObject {
        put("mechanism", "SCRAM")
        put("scram_type", type)
        put("rfc_str", rfc)
    }

    /** Login mechanisms the server accepts. Needs no login. Empty if the server won't say. */
    internal suspend fun mechanisms(rpc: RpcChannel): Set<String> = try {
        (rpc.call("auth.mechanism_choices") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
    } catch (e: RpcException) {
        emptySet()
    }

    /** The server's role inheritance table. Any session may read it; on failure only granted roles count. */
    internal suspend fun roleIncludes(rpc: RpcChannel): Map<String, List<String>> = runCatching {
        val params = buildJsonArray {
            add(JsonArray(emptyList()))
            add(buildJsonObject { put("select", buildJsonArray { add(JsonPrimitive("name")); add(JsonPrimitive("includes")) }) })
        }
        (rpc.call("privilege.roles", params) as JsonArray).mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val name = (o["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            name to (o["includes"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        }.toMap()
    }.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it else emptyMap() }

    private suspend fun loginEx(rpc: RpcChannel, expected: String, data: JsonObject): JsonObject {
        val resp = try {
            rpc.call("auth.login_ex", buildJsonArray { add(data) }, timeoutMs = 60_000) as? JsonObject
        } catch (e: RpcException) {
            // A server without the mechanism fails validation on login_data's mechanism field.
            if ("login_data" in e.reason && "mechanism" in e.reason) throw MechanismUnsupportedException()
            throw e
        } ?: throw LoginException("Unexpected login response")
        when (val t = resp["response_type"]?.jsonPrimitive?.contentOrNull) {
            expected -> return resp
            "AUTH_ERR" -> throw LoginException("Login rejected. Check the username and that the API key is valid and not revoked.")
            "EXPIRED" -> throw LoginException("This API key has expired. Create a new one in TrueNAS.")
            "DENIED" -> throw LoginException("Login denied by the server's security policy.")
            "OTP_REQUIRED" -> throw LoginException("This account requires two-factor login, which API keys can't complete.")
            "REDIRECT" -> throw LoginException("This node redirected login to its HA peer. Connect to the active controller.")
            else -> throw LoginException("Unexpected login response: $t")
        }
    }

    private fun JsonObject.rfc() = this["rfc_str"]?.jsonPrimitive?.contentOrNull
        ?: throw LoginException("Login response missing SCRAM data")

    companion object {
        const val TOO_OLD = "Keel needs TrueNAS 25.10 or later."

        // privilege.roles lists role names, as a list or a {"$set": [...]} wrapper on some versions.
        fun rolesOf(userInfo: JsonObject?): List<String> {
            val raw = (userInfo?.get("privilege") as? JsonObject)?.get("roles")
            val roles = raw as? JsonArray ?: (raw as? JsonObject)?.get("\$set") as? JsonArray ?: return emptyList()
            return roles.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
        }
    }
}
