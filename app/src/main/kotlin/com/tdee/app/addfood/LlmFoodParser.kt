package com.tdee.app.addfood

import android.util.Base64
import com.tdee.app.data.FoodItem
import com.tdee.app.data.JSON_MEDIA
import com.tdee.app.data.LlmProvider
import com.tdee.app.data.LlmSettings
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Client-direct, bring-your-own-key [FoodParser]. Reads the active provider/model/key from
 * [LlmSettings] and calls that provider's API directly (no proxy), asking for structured JSON food
 * items. Replaces the retired Cloudflare Worker; the system prompt and item schema are ported from it.
 *
 * With no key for the active provider, [parse] returns [ParseResult.Failure] with
 * [ParseErrorKind.NO_KEY] so the UI can prompt the user to add one in Settings (manual entry still
 * works). Transient failures (429/500/503, network) are retried; terminal ones map to a typed
 * [ParseErrorKind] with a short user-facing message.
 *
 * Adapter base URLs are injectable so the per-provider HTTP shapes can be exercised against a
 * MockWebServer in tests.
 */
class LlmFoodParser(
    private val settings: LlmSettings,
    private val client: OkHttpClient = OkHttpClient(),
    geminiBaseUrl: String = "https://generativelanguage.googleapis.com",
    openAiUrl: String = "https://api.openai.com/v1/chat/completions",
    anthropicUrl: String = "https://api.anthropic.com/v1/messages",
) : FoodParser {

    private val adapters: Map<LlmProvider, LlmAdapter> = mapOf(
        LlmProvider.GEMINI to GeminiAdapter(client, geminiBaseUrl),
        LlmProvider.OPENAI to OpenAiAdapter(client, openAiUrl),
        LlmProvider.ANTHROPIC to AnthropicAdapter(client, anthropicUrl),
    )

    override suspend fun parse(text: String, imageJpeg: ByteArray?): ParseResult {
        val provider = settings.provider
        val key = settings.keyFor(provider)
        if (key.isNullOrBlank()) {
            return ParseResult.Failure(
                ParseErrorKind.NO_KEY,
                "Add an API key in Settings to use meal parsing.",
            )
        }
        // Free-tier capacity moves between models: one answers 5xx "high demand" while another
        // answers at once. After the chosen model fails that way, try the other presets in order.
        val chosen = settings.modelFor(provider)
        val adapter = adapters.getValue(provider)
        var result = adapter.parse(text, chosen, key, imageJpeg)
        for (model in provider.models - chosen) {
            if ((result as? ParseResult.Failure)?.kind != ParseErrorKind.SERVER) break
            result = adapter.parse(text, model, key, imageJpeg)
        }
        return result
    }
}

// ---------------------------------------------------------------------------
// Adapters
// ---------------------------------------------------------------------------

/** One provider's request shape and response envelope. Visible for MockWebServer tests. */
internal abstract class LlmAdapter(private val client: OkHttpClient) {

    suspend fun parse(text: String, model: String, apiKey: String, imageJpeg: ByteArray? = null): ParseResult {
        val prompt = if (imageJpeg != null) LABEL_SYSTEM_PROMPT else SYSTEM_PROMPT
        val image = imageJpeg?.let { Base64.encodeToString(it, Base64.NO_WRAP) }
        val request = endpoint(model, apiKey)
            .post(body(model, prompt, userText(text, imageJpeg), image).toString().toRequestBody(JSON_MEDIA))
            .build()
        return when (val outcome = executeWithRetry(client, request, "the meal parser")) {
            is HttpOutcome.Error -> outcome.failure
            is HttpOutcome.Body -> try {
                parseItems(answer(JSONObject(outcome.text)))
            } catch (_: JSONException) {
                badResponse()
            }
        }
    }

    /** URL and auth headers. */
    protected abstract fun endpoint(model: String, apiKey: String): Request.Builder

    protected abstract fun body(model: String, prompt: String, text: String, imageBase64: String?): JSONObject

    /** The model's text inside the provider envelope [json]. */
    protected abstract fun answer(json: JSONObject): String
}

internal class GeminiAdapter(client: OkHttpClient, private val baseUrl: String) : LlmAdapter(client) {

    override fun endpoint(model: String, apiKey: String) = Request.Builder()
        .url("${baseUrl.trimEnd('/')}/v1beta/models/$model:generateContent")
        .header("x-goog-api-key", apiKey)

    override fun body(model: String, prompt: String, text: String, imageBase64: String?): JSONObject {
        val parts = JSONArray().put(JSONObject().put("text", text))
        if (imageBase64 != null) {
            val data = JSONObject().put("mimeType", "image/jpeg").put("data", imageBase64)
            parts.put(JSONObject().put("inlineData", data))
        }
        return JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0)
                    .put("responseMimeType", "application/json")
                    .put("responseSchema", geminiResponseSchema()),
            )
    }

    override fun answer(json: JSONObject): String =
        json.getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
            .getString("text")
}

internal class OpenAiAdapter(client: OkHttpClient, private val url: String) : LlmAdapter(client) {

    override fun endpoint(model: String, apiKey: String) =
        Request.Builder().url(url).header("Authorization", "Bearer $apiKey")

    override fun body(model: String, prompt: String, text: String, imageBase64: String?): JSONObject {
        val content: Any = if (imageBase64 == null) text else {
            val image = JSONObject().put("url", "data:image/jpeg;base64,$imageBase64")
            JSONArray()
                .put(JSONObject().put("type", "text").put("text", text))
                .put(JSONObject().put("type", "image_url").put("image_url", image))
        }
        return JSONObject()
            .put("model", model)
            .put("messages", JSONArray().put(message("system", prompt)).put(message("user", content)))
            .put("temperature", 0)
            .put("response_format", JSONObject().put("type", "json_object"))
    }

    override fun answer(json: JSONObject): String =
        json.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
}

internal class AnthropicAdapter(client: OkHttpClient, private val url: String) : LlmAdapter(client) {

    override fun endpoint(model: String, apiKey: String) =
        Request.Builder().url(url).header("x-api-key", apiKey).header("anthropic-version", "2023-06-01")

    override fun body(model: String, prompt: String, text: String, imageBase64: String?): JSONObject {
        val content: Any = if (imageBase64 == null) text else {
            val source = JSONObject()
                .put("type", "base64").put("media_type", "image/jpeg").put("data", imageBase64)
            JSONArray()
                .put(JSONObject().put("type", "image").put("source", source))
                .put(JSONObject().put("type", "text").put("text", text))
        }
        return JSONObject()
            .put("model", model)
            .put("max_tokens", 4096)
            .put("temperature", 0)
            .put("system", prompt)
            .put("messages", JSONArray().put(message("user", content)))
    }

    override fun answer(json: JSONObject): String =
        json.getJSONArray("content").getJSONObject(0).getString("text")
}

private fun message(role: String, content: Any) = JSONObject().put("role", role).put("content", content)

/** Text sent alongside an image part; providers dislike an empty user turn. */
private fun userText(text: String, imageJpeg: ByteArray?): String =
    if (imageJpeg != null && text.isBlank()) "Read this nutrition label." else text

/** Reads the model's JSON text. Throws [JSONException] when it is not of the requested form. */
private fun parseItems(jsonText: String): ParseResult {
    val obj = JSONObject(extractJsonObject(jsonText))
    val items = obj.optJSONArray("items") ?: return badResponse()
    val parsed = (0 until items.length()).map { i ->
        val o = items.getJSONObject(i)
        FoodItem(
            name = o.getString("name"),
            kcal = o.optDouble("kcal", 0.0),
            proteinG = o.optDouble("proteinG", 0.0),
            fatG = o.optDouble("fatG", 0.0),
            carbG = o.optDouble("carbG", 0.0),
            grams = if (o.has("grams") && !o.isNull("grams")) o.getDouble("grams") else null,
        )
    }
    val mealName = obj.optString("mealName").takeIf { it.isNotBlank() }
    return ParseResult.Success(parsed, mealName)
}

/** Trims any prose/markdown fencing around the JSON object (first `{` … last `}`). */
private fun extractJsonObject(text: String): String {
    val start = text.indexOf('{')
    val end = text.lastIndexOf('}')
    return if (start in 0 until end) text.substring(start, end + 1) else text
}

private fun badResponse() =
    ParseResult.Failure(ParseErrorKind.BAD_RESPONSE, "Unexpected response — try again.")

// ---------------------------------------------------------------------------
// Prompt + Gemini response schema (ported from the retired worker, minus "query")
// ---------------------------------------------------------------------------

private val SYSTEM_PROMPT = """
You convert a free-text meal description into structured food items.

Rules:
- Split the description into discrete foods. Do not split a single named dish (e.g. "chicken sandwich") into its components.
- Estimate a reasonable quantity, unit, and total grams for each item from the description and typical serving sizes.
- Estimate realistic calories and macronutrients for the WHOLE quantity stated (not per 100g). A plain black coffee is ~5 kcal, a pat of butter ~35 kcal.
- If the user names a specific brand or product you do not recognize, estimate from the closest common equivalent of that food type. Never refuse and never return zero for a named food. Keep the user's brand/product name in "name".
- If the text contains no food, return an empty items array.
- All numbers must be non-negative. Round to whole numbers.
- Also produce "mealName": a short display name for the whole meal (e.g. "Chicken sandwich & fries"), keeping the user's wording where sensible.
Return ONLY JSON of the form {"mealName":"","items":[{"name":"","displayQuantity":0,"unit":"","grams":0,"kcal":0,"proteinG":0,"fatG":0,"carbG":0}]}.
""".trim()

private val LABEL_SYSTEM_PROMPT = """
You read a photo of a food package's Nutrition Facts / nutrition information panel and transcribe it. This is OCR plus arithmetic, not estimation.

Rules:
- Report ONE item, for ONE serving as the label defines it.
- Put the serving size into "grams" (grams only). If the label gives a non-gram serving (e.g. ml, "1 cup"), set "grams" to the gram weight if the label also prints one, otherwise omit "grams". Set "displayQuantity" to 1 and "unit" to "serving".
- If the panel lists values per 100 g only (no per-serving numbers), report per 100 g instead: "grams" = 100, "unit" = "100 g".
- Use the label's own printed numbers verbatim. Do not round to typical values and do not substitute values from a similar product.
- If energy is printed only in kJ, convert to kcal by dividing by 4.184.
- "name": the product name from the package if legible, otherwise a short description of the food.
- "mealName": the same product name.
- If no nutrition panel is legible in the photo, return an empty items array. Do not guess.
Return ONLY JSON of the form {"mealName":"","items":[{"name":"","displayQuantity":0,"unit":"","grams":0,"kcal":0,"proteinG":0,"fatG":0,"carbG":0}]}.
""".trim()

private val ITEM_PROPS = listOf(
    "name", "displayQuantity", "unit", "grams", "kcal", "proteinG", "fatG", "carbG",
)

/** OpenAPI-subset schema for Gemini structured output (uppercase type enums). */
private fun geminiResponseSchema(): JSONObject {
    fun prop(type: String, desc: String) = JSONObject().put("type", type).put("description", desc)
    val itemProps = JSONObject()
        .put("name", prop("STRING", "Display name, e.g. 'Scrambled eggs'"))
        .put("displayQuantity", prop("NUMBER", "Numeric quantity, e.g. 2"))
        .put("unit", prop("STRING", "Unit, e.g. 'egg', 'cup', 'g'"))
        .put("grams", prop("NUMBER", "Estimated total mass in grams"))
        .put("kcal", prop("NUMBER", "Estimated total calories"))
        .put("proteinG", prop("NUMBER", "Estimated total protein in grams"))
        .put("fatG", prop("NUMBER", "Estimated total fat in grams"))
        .put("carbG", prop("NUMBER", "Estimated total carbohydrate in grams"))
    val itemSchema = JSONObject()
        .put("type", "OBJECT")
        .put("properties", itemProps)
        .put("required", JSONArray(ITEM_PROPS))
        .put("propertyOrdering", JSONArray(ITEM_PROPS))
    val properties = JSONObject()
        .put("mealName", prop("STRING", "Short display name for the whole meal, e.g. 'Chicken sandwich & fries'"))
        .put("items", JSONObject().put("type", "ARRAY").put("items", itemSchema))
    return JSONObject()
        .put("type", "OBJECT")
        .put("properties", properties)
        .put("required", JSONArray(listOf("mealName", "items")))
        .put("propertyOrdering", JSONArray(listOf("mealName", "items")))
}
