package com.tdee.app.addfood

import com.tdee.app.data.FoodItem
import com.tdee.app.data.extractProviderError
import com.tdee.app.data.send
import com.tdee.app.data.withRetry
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException
import java.net.UnknownHostException

/**
 * Drop-in seam for natural-language food parsing.
 *
 * Implemented by [LlmFoodParser] (client-direct, bring-your-own-key) — the app calls the user's
 * chosen LLM provider with a key stored on-device. The manual add-food form does not route through
 * this seam; it backs the "Describe a meal" parse/confirm flow.
 */
interface FoodParser {
    /**
     * Parse [text] (a natural-language food description, e.g. "2 eggs and a slice of toast") into
     * structured food items. Returns a [ParseResult.Success] (possibly with an empty list when the
     * text names no food) or a [ParseResult.Failure] that the UI surfaces to the user.
     *
     * When [imageJpeg] is non-null, it is a JPEG photo of a nutrition label; the parser transcribes
     * the printed table instead of estimating from prose, and [text] may then be blank.
     */
    suspend fun parse(text: String, imageJpeg: ByteArray? = null): ParseResult
}

/**
 * Outcome of [FoodParser.parse]: either parsed [items][ParseResult.Success.items] or a typed
 * [failure][ParseResult.Failure] carrying a short, user-facing [message][ParseResult.Failure.message].
 */
sealed interface ParseResult {
    data class Success(val items: List<FoodItem>, val mealName: String? = null) : ParseResult
    data class Failure(val kind: ParseErrorKind, val message: String) : ParseResult
}

/** Why a parse failed — drives messaging and (future) retry/UX decisions. */
enum class ParseErrorKind { NO_KEY, NETWORK, RATE_LIMITED, AUTH, SERVER, BAD_RESPONSE, UNKNOWN }

internal sealed interface HttpOutcome {
    data class Body(val text: String) : HttpOutcome

    /**
     * A terminal failure. [code] is the HTTP status when the server answered, or null when the
     * call never completed. Callers that must tell one status from another (a 404 meaning "no such
     * product") need it, because [failure] carries only a coarse kind.
     */
    data class Error(val failure: ParseResult.Failure, val code: Int? = null) : HttpOutcome
}

/**
 * Sends [request] with [withRetry] and maps a terminal failure to a typed [ParseErrorKind].
 *
 * @param serviceLabel names what was being reached, for the network-failure message (e.g. "the
 * meal parser", "Open Food Facts").
 */
internal suspend fun executeWithRetry(client: OkHttpClient, request: Request, serviceLabel: String): HttpOutcome =
    try {
        val reply = withRetry { client.send(request) }
        if (reply.isSuccessful) HttpOutcome.Body(reply.body)
        else HttpOutcome.Error(mapHttpError(reply.code, reply.body), reply.code)
    } catch (e: IOException) {
        HttpOutcome.Error(ParseResult.Failure(ParseErrorKind.NETWORK, networkErrorMessage(e, serviceLabel)))
    }

/** Honest, non-technical wording for [e], distinguishing "offline" from "reachable but failed". */
internal fun networkErrorMessage(e: IOException, serviceLabel: String): String = when (e) {
    is UnknownHostException -> "No internet connection."
    is InterruptedIOException -> "Couldn't reach $serviceLabel in time — try again."
    else -> "Couldn't reach $serviceLabel — try again."
}

internal fun mapHttpError(code: Int, body: String): ParseResult.Failure = when {
    code == 401 || code == 403 ->
        ParseResult.Failure(ParseErrorKind.AUTH, "Invalid API key — check it in Settings.")
    code == 429 ->
        ParseResult.Failure(ParseErrorKind.RATE_LIMITED, "Rate limited — try again in a moment.")
    // A 5xx usually says something worth reading. Gemini answers an overloaded model with
    // "This model is currently experiencing high demand", which tells the user to wait rather
    // than to go hunting for a fault of their own. Fall back to the generic wording only when
    // the body carries no reason.
    code in 500..599 ->
        ParseResult.Failure(
            ParseErrorKind.SERVER,
            extractProviderError(body) ?: "The provider had an error — try again.",
        )
    // Other terminal errors (notably 400 — bad request, model not found, "credit balance too low",
    // etc.) carry an actionable reason from the provider. Surface it instead of a generic message.
    else ->
        ParseResult.Failure(
            ParseErrorKind.UNKNOWN,
            extractProviderError(body) ?: "Couldn't parse the meal — try again.",
        )
}
