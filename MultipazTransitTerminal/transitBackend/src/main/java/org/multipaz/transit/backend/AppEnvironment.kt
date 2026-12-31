package org.multipaz.transit.backend

import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.multipaz.crypto.SecretKey
import org.multipaz.crypto.AsymmetricKey
import org.multipaz.crypto.secureZero
import org.multipaz.rpc.backend.BackendEnvironment
import org.multipaz.rpc.backend.Configuration
import org.multipaz.rpc.handler.AesGcmCipher
import org.multipaz.rpc.handler.RpcAuthInspector
import org.multipaz.rpc.handler.RpcAuthInspectorAssertion
import org.multipaz.rpc.handler.RpcNotifications
import org.multipaz.rpc.handler.RpcNotificationsLocalPoll
import org.multipaz.rpc.handler.RpcPoll
import org.multipaz.rpc.handler.SimpleCipher
import org.multipaz.storage.Storage
import org.multipaz.storage.StorageTableSpec
import org.multipaz.storage.ephemeral.EphemeralStorage
import org.multipaz.storage.jdbc.JdbcStorage
import org.multipaz.crypto.Crypto
import java.io.File
import kotlin.reflect.KClass
import kotlin.reflect.cast

/**
 * Server-side [BackendEnvironment], replacing the legacy
 * `org.multipaz.server.common.ServerEnvironment`. Built entirely on core
 * `org.multipaz:multipaz` primitives.
 *
 * Registers: [Configuration] (the [ServerConfig]), [Storage] (JDBC or ephemeral
 * based on `database_engine`), an HTTP client, the device-attestation
 * [RpcAuthInspector] (`RpcAuthInspectorAssertion.Default`), the RPC state cipher
 * backed by a persistent server key, and local RPC notification/poll
 * infrastructure.
 */
class AppEnvironment private constructor() : BackendEnvironment {
    private val instances = mutableMapOf<KClass<*>, Any>()

    override fun <T : Any> getInterface(clazz: KClass<T>): T? {
        return instances[clazz]?.let { clazz.cast(it) }
    }

    companion object {
        /**
         * Creates and asynchronously initializes an [AppEnvironment].
         *
         * @return a [Deferred] that completes when initialization is finished.
         */
        fun create(configuration: ServerConfig): Deferred<AppEnvironment> {
            return CoroutineScope(Dispatchers.Default).async {
                initialize(configuration)
            }
        }

        private suspend fun initialize(configuration: ServerConfig): AppEnvironment {
            val env = AppEnvironment()
            env.instances[Configuration::class] = configuration

            withContext(env) {
                val storage = when (val engine = configuration.getValue("database_engine")) {
                    "jdbc", null -> JdbcStorage(
                        configuration.getValue("database_connection") ?: defaultDatabase(),
                        configuration.getValue("database_user") ?: "",
                        configuration.getValue("database_password") ?: ""
                    )
                    "ephemeral" -> EphemeralStorage()
                    else -> throw IllegalArgumentException("Unknown database engine: $engine")
                }
                env.instances[Storage::class] = storage

                val httpClient = HttpClient(Java) {
                    install(HttpTimeout)
                    followRedirects = false
                }
                env.instances[HttpClient::class] = httpClient

                env.instances[RpcAuthInspector::class] = RpcAuthInspectorAssertion.Default

                val messageEncryptionKey = persistentServerKey(name = "rpc")
                val keyBytes = messageEncryptionKey.toByteArray()
                val cipher = AesGcmCipher(SecretKey(keyBytes))
                keyBytes.secureZero()
                env.instances[SimpleCipher::class] = cipher

                val localPoll = RpcNotificationsLocalPoll(cipher)
                env.instances[RpcPoll::class] = localPoll
                env.instances[RpcNotifications::class] = localPoll
            }

            return env
        }

        private fun defaultDatabase(): String {
            val dbFile = File("environment/db/db.hsqldb").absoluteFile
            if (!dbFile.canRead()) {
                val parent = File(dbFile.parent)
                if (!parent.exists()) {
                    if (!parent.mkdirs()) {
                        throw Exception("Cannot create database folder ${parent.absolutePath}")
                    }
                }
            }
            return "jdbc:hsqldb:file:${dbFile.absolutePath}"
        }
    }
}

/**
 * Loads/creates a random sequence of bytes that can be used as a symmetric key that
 * does not change across server invocations (replacement for the legacy
 * `org.multipaz.server.common.persistentServerKey`).
 *
 * @param length length of the key in bytes (16 by default)
 * @param name name of the key, distinct names result in distinct keys ("default" by default)
 */
suspend fun persistentServerKey(length: Int = 16, name: String = "default"): ByteString {
    val storage = BackendEnvironment.getInterface(Storage::class)!!
    val table = storage.getTable(serverKeyTableSpec)
    return serverKeyLock.withLock {
        table.get(name)
            ?: ByteString(Crypto.secureRandom.nextBytes(length)).also {
                table.insert(key = name, data = it)
            }
    }
}

private val serverKeyLock = Mutex()

private val serverKeyTableSpec = StorageTableSpec(
    name = "ServerKey",
    supportPartitions = false,
    supportExpiration = false
)

/**
 * Base URL of this server, from the `base_url` setting if present, otherwise derived
 * from `server_host` (defaulting to `localhost`) and `server_port`. Replacement for
 * the legacy `org.multipaz.server.common.BackendEnvironment.getBaseUrl()`.
 */
suspend fun backendBaseUrl(): String {
    val configuration = BackendEnvironment.getInterface(Configuration::class)!!
    val baseUrl = configuration.getValue("base_url")
    if (baseUrl != null) {
        return baseUrl
    }
    val host = configuration.getValue("server_host") ?: "localhost"
    val port = configuration.getValue("server_port")!!
    return "http://$host:$port"
}

/**
 * Loads the server's payment-processor identity (private key + certificate chain)
 * from configuration. Replacement for the legacy
 * `getServerIdentity(ServerIdentity.PAYMENT_PROCESSOR)`: the terminal never
 * enrolls with a CA, the key comes entirely from the `server_identities`
 * `payment_processor` entry.
 *
 * @throws IllegalStateException when the identity is not configured
 * @throws IllegalArgumentException when the key JSON is malformed or the `x5c`
 *   chain does not certify the key
 */
fun paymentProcessorIdentity(configuration: Configuration): AsymmetricKey {
    val identitiesJson = configuration.getValue("server_identities")
        ?: throw IllegalStateException("'server_identities' is not configured")
    val keyJson = Json.parseToJsonElement(identitiesJson).jsonObject["payment_processor"]
        ?: throw IllegalStateException("'server_identities.payment_processor' is not configured")
    return AsymmetricKey.parseExplicit(keyJson)
}
