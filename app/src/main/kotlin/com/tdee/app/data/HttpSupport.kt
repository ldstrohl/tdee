package com.tdee.app.data

import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.resumeWithException

/** HTTP helpers shared by the LLM adapters, Open Food Facts and Google Drive. */

internal val JSON_MEDIA = "application/json".toMediaType()
internal const val MAX_ATTEMPTS = 3

internal class HttpReply(val code: Int, val body: String) {
    val isSuccessful get() = code in 200..299
}

/** Sends [request] without blocking a thread. Cancelling the coroutine cancels the call. */
internal suspend fun OkHttpClient.send(request: Request): HttpReply = suspendCancellableCoroutine { cont ->
    val call = newCall(request)
    cont.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)

        override fun onResponse(call: Call, response: Response) = cont.resumeWith(
            runCatching { response.use { HttpReply(it.code, it.body?.string().orEmpty()) } },
        )
    })
}

/**
 * Runs [send] up to [MAX_ATTEMPTS] times while it ends in a 429, a 5xx or a network error, with a
 * linearly growing delay. Returns the last reply, or throws the last [IOException].
 */
internal suspend fun withRetry(backoffMs: Long = 400L, send: suspend () -> HttpReply): HttpReply {
    for (attempt in 1 until MAX_ATTEMPTS) {
        try {
            val reply = send()
            if (reply.code != 429 && reply.code !in 500..599) return reply
        } catch (_: IOException) {
            // Try again.
        }
        delay(backoffMs * attempt)
    }
    return send()
}

/** Error text from a JSON envelope. Gemini, OpenAI, Anthropic and Google Drive all use `error.message`. */
internal fun extractProviderError(body: String): String? =
    runCatching { JSONObject(body).getJSONObject("error").getString("message") }
        .getOrNull()?.takeIf { it.isNotBlank() }
