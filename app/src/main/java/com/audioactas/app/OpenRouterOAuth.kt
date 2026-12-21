package com.audioactas.app

import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

object OpenRouterOAuth {
    const val CALLBACK_URL = "audioactas://oauth/openrouter"

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    fun generateCodeVerifier(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    fun buildAuthUri(codeVerifier: String): Uri {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(codeVerifier.toByteArray(Charsets.US_ASCII))
        val challenge = Base64.encodeToString(
            digest,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )

        return Uri.parse("https://openrouter.ai/auth")
            .buildUpon()
            .appendQueryParameter("callback_url", CALLBACK_URL)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .build()
    }

    suspend fun exchangeCodeForKey(code: String, codeVerifier: String): String =
        withContext(Dispatchers.IO) {
            val payload = JSONObject().apply {
                put("code", code)
                put("code_verifier", codeVerifier)
                put("code_challenge_method", "S256")
            }

            val request = Request.Builder()
                .url("https://openrouter.ai/api/v1/auth/keys")
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IllegalStateException("Error al obtener llave de OpenRouter (${response.code}): $body")
                }
                val json = JSONObject(body)
                val key = json.optString("key", "")
                if (key.isBlank()) {
                    throw IllegalStateException("OpenRouter no devolvió una llave válida.")
                }
                key
            }
        }
}
