package com.gemini.agent.client

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.gemini.agent.models.UIAction
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

class GeminiClient(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()
    private val gson = Gson()

    private val toolsArray: JsonArray by lazy {
        fun tool(name: String, desc: String, props: JsonObject, req: List<String>): JsonObject {
            val params = JsonObject().apply {
                addProperty("type", "object")
                add("properties", props)
                if (req.isNotEmpty()) add("required", JsonArray().apply { req.forEach { add(it) } })
            }
            return JsonObject().apply {
                addProperty("type", "function")
                add("function", JsonObject().apply {
                    addProperty("name", name)
                    addProperty("description", desc)
                    add("parameters", params)
                })
            }
        }
        fun intProp(d: String) = JsonObject().apply { addProperty("type", "integer"); addProperty("description", d) }
        fun strProp(d: String) = JsonObject().apply { addProperty("type", "string"); addProperty("description", d) }

        JsonArray().apply {
            add(tool("click_at", "Tap screen at x,y (0-999)", JsonObject().apply { add("x", intProp("x")); add("y", intProp("y")) }, listOf("x", "y")))
            add(tool("type_text_at", "Type text at x,y (0-999)", JsonObject().apply { add("x", intProp("x")); add("y", intProp("y")); add("text", strProp("text")) }, listOf("x", "y", "text")))
            add(tool("scroll_document", "Scroll screen", JsonObject().apply { add("direction", strProp("up, down, left, right")) }, listOf("direction")))
            add(tool("go_back", "Go back", JsonObject(), emptyList()))
            add(tool("search", "Go home", JsonObject(), emptyList()))
            add(tool("navigate", "Open URL", JsonObject().apply { add("url", strProp("url")) }, listOf("url")))
        }
    }

    private fun getApiKey(): String =
        context.getSharedPreferences("GeminiAgentPrefs", Context.MODE_PRIVATE)
            .getString("gemini_api_key", "")?.trim() ?: ""

    companion object {
        private const val TAG = "GeminiClient"
        private const val MODEL = "qwen/qwen2.5-vl-72b-instruct:free"
        private const val API_URL = "https://openrouter.ai"
    }

    suspend fun getNextAction(task: String, screenshot: Bitmap, isFirstTurn: Boolean): UIAction? =
        withContext(Dispatchers.IO) {
            try {
                val response = client.newCall(buildRequest(task, screenshot, isFirstTurn)).execute()
                val bodyStr = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    Log.e(TAG, "API failed: ${response.code} - $bodyStr")
                    return@withContext UIAction(type = "error", message = "API Error: ${response.code} - $bodyStr")
                }
                parseResponse(bodyStr)
            } catch (e: Exception) {
                Log.e(TAG, "API exception", e)
                UIAction(type = "error", message = "Client Error: ${e.message}")
            }
        }

    private fun buildRequest(task: String, screenshot: Bitmap, isFirstTurn: Boolean): Request {
        val img = bitmapToBase64(screenshot)
        val prompt = if (isFirstTurn) {
            "You are an Android automation agent. Execute: $task. Use the provided tools. Coordinates x,y are 0-999. If finished, reply Done."
        } else {
            "Continue task: $task. Use the provided tools. Coordinates x,y are 0-999. If finished, reply Done."
        }

        val content = JsonArray().apply {
            add(JsonObject().apply { addProperty("type", "text"); addProperty("text", prompt) })
            add(JsonObject().apply { addProperty("type", "image_url"); add("image_url", JsonObject().apply { addProperty("url", "data:image/jpeg;base64,$img") }) })
        }

        val reqJson = JsonObject().apply {
            addProperty("model", MODEL)
            add("messages", JsonArray().apply { add(JsonObject().apply { addProperty("role", "user"); add("content", content) }) })
            add("tools", toolsArray)
            addProperty("tool_choice", "auto")
            addProperty("temperature", 0.1)
            addProperty("max_tokens", 1000)
        }

        return Request.Builder()
            .url(API_URL)
            .addHeader("Authorization", "Bearer ${getApiKey()}")
            .addHeader("HTTP-Referer", "https://github.com")
            .addHeader("X-Title", "Android Agent")
            .post(reqJson.toString().toRequestBody("application/json".toMediaType()))
            .build()
    }

    private fun parseResponse(responseBody: String?): UIAction? {
        if (responseBody.isNullOrEmpty()) return null
        return try {
            val json = gson.fromJson(responseBody, JsonObject::class.java)
            val msg = json.getAsJsonArray("choices")?.get(0)?.asJsonObject?.getAsJsonObject("message") ?: return null
            val calls = msg.getAsJsonArray("tool_calls")

            if (calls == null || calls.size() == 0) {
                val text = if (msg.has("content") && !msg.get("content").isJsonNull) msg.get("content").asString else null
                return if (text != null) UIAction(type = "wait", duration = 500, isComplete = true, message = text) else defaultAction()
            }

            val fn = calls[0].asJsonObject.getAsJsonObject("function")
            val name = fn.get("name").asString
            val args = gson.fromJson(fn.get("arguments").asString, JsonObject::class.java)

            when (name) {
                "click_at" -> UIAction(type = "tap", x = scale(args.get("x")?.asInt ?: 0, 1080), y = scale(args.get("y")?.asInt ?: 0, 2400))
                "type_text_at" -> UIAction(type = "type", x = scale(args.get("x")?.asInt ?: 0, 1080), y = scale(args.get("y")?.asInt ?: 0, 2400), text = args.get("text")?.asString)
                "scroll_document" -> UIAction(type = "scroll", direction = args.get("direction")?.asString)
                "go_back" -> UIAction(type = "back")
                "search" -> UIAction(type = "home")
                "navigate" -> UIAction(type = "navigate", text = args.get("url")?.asString)
                else -> defaultAction()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Parse error", e)
            defaultAction()
        }
    }

    private fun scale(v: Int, dim: Int): Int = (v * dim) / 1000

    private fun bitmapToBase64(bitmap: Bitmap): String {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 75, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun defaultAction(): UIAction = UIAction(type = "wait", duration = 2000, message = "Waiting...")
}
