package com.vyzorix.connector.command

import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The `APP_*` command executors.
 *
 * Each is a thin translation from a cloud command to a supervisor control call. The
 * supervisor is the only component that knows the app's live state, so reads are
 * commands too: `APP_LIST`, `APP_LOGS`, `APP_EVENTS` and `APP_ENV` are low-risk,
 * stateless reads on the same signed command plane.
 */
object AppCommands {
    /** `APP_LIST` — the runtime snapshot, with monotonic ages converted to wall clock. */
    class List(
        private val client: AppControlClient,
    ) : CommandExecutor {
        override fun execute(args: String): CommandOutcome {
            val reply = client.call("status")
            if (!reply.success) return reply
            return try {
                CommandOutcome.ok(convertStatus(reply.output))
            } catch (e: Exception) {
                CommandOutcome.failed("unreadable app state: ${e.message}")
            }
        }
    }

    /** `APP_LOGS` — the redacted tail of one app's log. */
    class Logs(
        private val client: AppControlClient,
        private val redactor: DeviceRedactor,
    ) : CommandExecutor {
        override fun execute(args: String): CommandOutcome {
            val name = appName(args) ?: return CommandOutcome.failed("logs requires an app name")
            val obj = parseObject(args)
            val lines =
                obj
                    ?.get("lines")
                    ?.jsonPrimitive
                    ?.content
                    ?.toIntOrNull() ?: 200

            val reply =
                client.callRaw(
                    "logs",
                    buildJsonObject {
                        put("name", name)
                        put("lines", lines)
                        put("json", true)
                    }.toString(),
                )
            if (!reply.ok) return CommandOutcome.failed(reply.error ?: "logs failed")

            return try {
                val redacted = redactor.redactLogs(name, reply.result.orEmpty())
                CommandOutcome.ok(redacted.json)
            } catch (e: Exception) {
                CommandOutcome.failed("redaction_failed: ${e.message}")
            }
        }
    }

    /** `APP_EVENTS` — the redacted timeline for one app. */
    class Events(
        private val client: AppControlClient,
        private val redactor: DeviceRedactor,
    ) : CommandExecutor {
        override fun execute(args: String): CommandOutcome {
            val name = appName(args) ?: return CommandOutcome.failed("events requires an app name")
            val obj = parseObject(args)
            val limit =
                obj
                    ?.get("limit")
                    ?.jsonPrimitive
                    ?.content
                    ?.toIntOrNull() ?: 50
            val before =
                obj
                    ?.get("before")
                    ?.jsonPrimitive
                    ?.content
                    .orEmpty()

            val reply =
                client.callRaw(
                    "events",
                    buildJsonObject {
                        put("name", name)
                        put("limit", limit)
                        if (before.isNotEmpty()) put("before", before)
                    }.toString(),
                )
            if (!reply.ok) return CommandOutcome.failed(reply.error ?: "events failed")

            return try {
                val redacted = redactor.redactEvents(name, reply.result.orEmpty())
                CommandOutcome.ok(convertEvents(redacted.json))
            } catch (e: Exception) {
                CommandOutcome.failed("redaction_failed: ${e.message}")
            }
        }
    }

    /** `APP_ENV` — plain env values and secret names, redacted. */
    class Env(
        private val client: AppControlClient,
        private val redactor: DeviceRedactor,
    ) : CommandExecutor {
        override fun execute(args: String): CommandOutcome {
            val name = appName(args) ?: return CommandOutcome.failed("env requires an app name")
            val reply =
                client.callRaw(
                    "env",
                    buildJsonObject {
                        put("name", name)
                        put("json", true)
                    }.toString(),
                )
            if (!reply.ok) return CommandOutcome.failed(reply.error ?: "env failed")

            return try {
                val redacted = redactor.redactEnv(name, reply.result.orEmpty())
                CommandOutcome.ok(redacted.json)
            } catch (e: Exception) {
                CommandOutcome.failed("redaction_failed: ${e.message}")
            }
        }
    }

    /** `APP_ENV_SET` — replace an app's plain env and optionally restart it. */
    class SetEnv(
        private val client: AppControlClient,
    ) : CommandExecutor {
        override fun execute(args: String): CommandOutcome {
            val name = appName(args) ?: return CommandOutcome.failed("env_set requires an app name")
            val obj = parseObject(args) ?: return CommandOutcome.failed("env_set requires a body")
            val env =
                obj["env"] as? JsonObject ?: return CommandOutcome.failed("env_set requires env")
            val restart = obj["restart"]?.jsonPrimitive?.booleanOrNull ?: true

            val reply =
                client.callRaw(
                    "setenv",
                    buildJsonObject {
                        put("name", name)
                        put("env", env)
                        put("restart", restart)
                    }.toString(),
                )
            if (!reply.ok) return CommandOutcome.failed(reply.error ?: "env_set failed")
            return CommandOutcome.ok(reply.result.orEmpty())
        }
    }

    /** `APP_START` — start a named app. */
    class Start(
        private val client: AppControlClient,
    ) : CommandExecutor {
        override fun execute(args: String): CommandOutcome = control(client, args, "start")
    }

    /** `APP_STOP` — stop a named app. */
    class Stop(
        private val client: AppControlClient,
    ) : CommandExecutor {
        override fun execute(args: String): CommandOutcome = control(client, args, "stop")
    }

    /** `APP_RESTART` — stop then start. */
    class Restart(
        private val client: AppControlClient,
    ) : CommandExecutor {
        override fun execute(args: String): CommandOutcome = control(client, args, "restart")
    }

    /** `APP_EXPOSE` — start a proxy; a `lan` bind mints a one-time token. */
    class Expose(
        private val client: AppControlClient,
    ) : CommandExecutor {
        override fun execute(args: String): CommandOutcome {
            val name = appName(args) ?: return CommandOutcome.failed("expose requires an app name")
            val mode = parseObject(args)?.get("bind")?.jsonPrimitive?.content ?: "loopback"
            val bind = if (mode == "lan") "0.0.0.0" else "127.0.0.1"
            val token = if (mode == "lan") mintToken() else ""

            val reply =
                client.call(
                    "expose",
                    mapOf("name" to name, "bind" to bind, "token" to token),
                )
            if (!reply.success) return reply

            val json =
                buildJsonObject {
                    put("app", name)
                    put("mode", mode)
                    put("bind", bind)
                    put("address", reply.output)
                    put("tokenRequired", mode == "lan")
                    if (mode == "lan") put("token", token)
                }
            return CommandOutcome.ok(json.toString())
        }
    }

    /** `APP_UNEXPOSE` — stop the proxy. */
    class Unexpose(
        private val client: AppControlClient,
    ) : CommandExecutor {
        override fun execute(args: String): CommandOutcome {
            val name =
                appName(args) ?: return CommandOutcome.failed("unexpose requires an app name")
            val reply = client.call("unexpose", mapOf("name" to name))
            if (!reply.success) return reply
            val json =
                buildJsonObject {
                    put("app", name)
                    put("address", "")
                }
            return CommandOutcome.ok(json.toString())
        }
    }

    private fun control(
        client: AppControlClient,
        args: String,
        op: String,
    ): CommandOutcome {
        val name = appName(args) ?: return CommandOutcome.failed("$op requires an app name")
        val outcome = client.call(op, mapOf("name" to name))
        if (!outcome.success) return outcome

        val state = if (op == "stop") "stopped" else "running"
        val json =
            buildJsonObject {
                put("app", name)
                put("state", state)
                put("changed", true)
            }
        return CommandOutcome.ok(json.toString())
    }

    private fun appName(args: String): String? =
        try {
            AppCommandArgs.name(args).takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        }

    private fun parseObject(args: String): JsonObject? =
        try {
            Json.parseToJsonElement(args).jsonObject
        } catch (e: Exception) {
            null
        }

    private fun mintToken(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /**
     * Converts the supervisor's monotonic ages into wall-clock instants, so the
     * server never has to know the supervisor's clock origin.
     */
    private fun convertStatus(raw: String): String {
        val now = System.currentTimeMillis()
        val root = Json.parseToJsonElement(raw).jsonObject
        val supervisorNow = root["nowMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
        val apps = root["apps"] as? JsonArray ?: return raw

        val converted =
            buildJsonArray {
                for (app in apps) {
                    val obj = app.jsonObject
                    val startedAgo =
                        obj["startedAgoMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                    val nextIn = obj["nextStartInMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                    val lastExit = obj["lastExit"] as? JsonObject
                    val exposure = obj["exposure"] as? JsonObject

                    add(
                        buildJsonObject {
                            obj.forEach { (key, value) ->
                                if (key !in
                                    setOf(
                                        "startedAgoMs",
                                        "nextStartInMs",
                                        "lastExit",
                                        "exposure",
                                        "nowMs",
                                    )
                                ) {
                                    put(key, value)
                                }
                            }
                            put("startedAt", if (startedAgo > 0) now - startedAgo else 0)
                            put("nextStartAt", if (nextIn > 0) now + nextIn else 0)
                            put(
                                "lastExit",
                                if (lastExit == null) {
                                    JsonPrimitive(null as String?)
                                } else {
                                    buildJsonObject {
                                        put("kind", lastExit["kind"] ?: JsonPrimitive(""))
                                        put("code", lastExit["code"] ?: JsonPrimitive(0))
                                        val at =
                                            lastExit["atMs"]?.jsonPrimitive?.content?.toLongOrNull()
                                                ?: 0L
                                        put(
                                            "at",
                                            if (at > 0 &&
                                                supervisorNow > 0
                                            ) {
                                                now - (supervisorNow - at)
                                            } else {
                                                now
                                            },
                                        )
                                    }
                                },
                            )
                            put(
                                "exposure",
                                if (exposure == null) {
                                    buildJsonObject { put("mode", "not_exposed") }
                                } else {
                                    buildJsonObject {
                                        val bind =
                                            exposure["bind"]
                                                ?.jsonPrimitive
                                                ?.content
                                                .orEmpty()
                                        val mode =
                                            when {
                                                exposure["mode"]?.jsonPrimitive?.content ==
                                                    "not_exposed" -> "not_exposed"
                                                bind == "0.0.0.0" -> "lan"
                                                else -> "loopback"
                                            }
                                        put("mode", mode)
                                        put("bind", bind)
                                        put("address", exposure["address"] ?: JsonPrimitive(""))
                                        put(
                                            "tokenRequired",
                                            exposure["tokenRequired"] ?: JsonPrimitive(false),
                                        )
                                    }
                                },
                            )
                        },
                    )
                }
            }

        val out =
            buildJsonObject {
                root.forEach { (key, value) ->
                    if (key != "apps" &&
                        key != "nowMs"
                    ) {
                        put(key, value)
                    }
                }
                put("observedAt", now)
                put("apps", converted)
            }
        return out.toString()
    }

    private fun convertEvents(raw: String): String {
        val now = System.currentTimeMillis()
        val root = Json.parseToJsonElement(raw).jsonObject
        val supervisorNow = root["nowMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
        val events = root["events"] as? JsonArray ?: return raw

        val converted =
            buildJsonArray {
                for (event in events) {
                    val obj = event.jsonObject
                    val at = obj["atMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                    val next = obj["nextStartMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                    add(
                        buildJsonObject {
                            obj.forEach { (key, value) ->
                                if (key !in setOf("atMs", "nextStartMs", "nowMs")) put(key, value)
                            }
                            put(
                                "at",
                                if (at > 0 &&
                                    supervisorNow > 0
                                ) {
                                    now - (supervisorNow - at)
                                } else {
                                    now
                                },
                            )
                            if (next > 0) put("nextStartAt", now + (next - supervisorNow))
                        },
                    )
                }
            }

        val out =
            buildJsonObject {
                root.forEach { (key, value) ->
                    if (key != "events" &&
                        key != "nowMs"
                    ) {
                        put(key, value)
                    }
                }
                put("events", converted)
                put("observedAt", now)
            }
        return out.toString()
    }
}
