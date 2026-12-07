package ru.mycapital.app.data

import org.json.JSONObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

internal object PortfolioSyncApi {
    private const val BASE_URL = "https://apsqpdkmqfzetcevlxnw.supabase.co/functions/v1"
    // Supabase publishable key is intentionally public; private tables grant it no direct access.
    private const val PUBLISHABLE_KEY = "sb_publishable_kKoYwkVdeX7WZ7sTA9M6jQ_EztnIKtz"
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()

    fun pair(code: String): String {
        require(code.matches(Regex("^[a-fA-F0-9]{64}$"))) {
            "Код подключения имеет неверный формат."
        }
        val body = JSONObject().put("code", code.lowercase())
            .put("deviceLabel", "MyCapital Android").toString()
        val response = execute(
            Request.Builder().url("$BASE_URL/mycapital-pair-device")
                .post(body.toRequestBody(jsonMediaType)).build()
        )
        val token = response.optString("uploadToken")
        require(token.matches(Regex("^[a-f0-9]{64}$"))) {
            "Сервер не вернул корректный токен устройства."
        }
        return token
    }

    fun disconnect(token: String) {
        execute(
            Request.Builder().url("$BASE_URL/mycapital-disconnect-device")
                .header("Authorization", "Bearer $token")
                .post("{}".toRequestBody(jsonMediaType)).build()
        )
    }

    fun upload(token: String, snapshot: SyncSnapshotEnvelope) {
        val body = JSONObject().put("payloadJson", snapshot.payloadJson)
            .put("sha256", snapshot.sha256).toString()
        execute(
            Request.Builder().url("$BASE_URL/mycapital-upload-snapshot")
                .header("Authorization", "Bearer $token")
                .post(body.toRequestBody(jsonMediaType)).build()
        )
    }

    private fun execute(request: Request): JSONObject {
        client.newCall(request.newBuilder().header("apikey", PUBLISHABLE_KEY).build()).execute().use { response ->
            val responseText = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val safeMessage = runCatching { JSONObject(responseText).optString("error") }
                    .getOrDefault("")
                throw IllegalStateException(
                    when (response.code) {
                        401 -> "Подключение MyCapital отозвано или истекло. Подключите устройство заново."
                        413 -> "Снимок портфеля слишком большой для синхронизации."
                        429 -> "Слишком много запросов. Повторите позже."
                        else -> if (safeMessage.isNotBlank()) "Ошибка синхронизации: $safeMessage"
                                else "Сервер синхронизации временно недоступен (" + response.code + ")."
                    }
                )
            }
            return if (responseText.isBlank()) JSONObject() else JSONObject(responseText)
        }
    }
}
