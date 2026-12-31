package org.multipaz.transit.backend

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.multipaz.rpc.backend.Configuration
import java.io.File

/**
 * Server configuration, replacing the legacy `org.multipaz.server.common.ServerConfiguration`.
 *
 * Reads configuration from the `default_configuration.json` classpath resource (from
 * `src/main/resources/resources/`) and applies `-config <file>` / `-param key=value`
 * command-line arguments on top of it, last one wins.
 */
class ServerConfig(args: Array<String>) : Configuration {
    private val values: Map<String, String>

    init {
        val map = mutableMapOf<String, String>()
        val jsonText = javaClass.getResourceAsStream("/resources/default_configuration.json")
            ?.bufferedReader()?.readText()
        applyJsonConfiguration(map, jsonText)
        var i = 0
        while (i < args.size) {
            val arg = args[i++]
            val value = if (i < args.size) args[i++] else ""
            when (arg) {
                "-config" -> applyJsonConfiguration(map, File(value).readText())
                "-param" -> {
                    val index = value.indexOf('=')
                    if (index < 0) {
                        throw IllegalArgumentException("No '=' in param: '$value'")
                    }
                    map[value.take(index)] = value.substring(index + 1)
                }
                else -> {
                    println("Unknown command-line argument: $arg")
                    break
                }
            }
        }
        values = map.toMap()
    }

    private fun applyJsonConfiguration(map: MutableMap<String, String>, jsonText: String?) {
        if (jsonText == null) {
            return
        }
        val json = Json.parseToJsonElement(jsonText) as JsonObject
        for (entry in json) {
            val value = entry.value
            map[entry.key] = if (value is JsonPrimitive) {
                value.content
            } else {
                value.toString()
            }
        }
    }

    override fun getValue(key: String): String? = values[key]

    /** Port to bind the server to, from the `server_port` setting. Must be set. */
    val serverPort: Int get() = getValue("server_port")!!.toInt()

    /** Host to bind the server to, from the `server_host` setting. `null` if not configured. */
    val serverHost: String? get() = getValue("server_host")

    /**
     * Base URL of the server: the `base_url` setting if present, otherwise derived
     * from [serverHost] (defaulting to `localhost`) and [serverPort].
     */
    val baseUrl: String get() = getValue("base_url")
        ?: ("http://" + (serverHost ?: "localhost") + ":" + serverPort)
}
