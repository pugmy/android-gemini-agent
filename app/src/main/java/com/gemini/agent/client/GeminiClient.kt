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

    private fun getApiKey(): String =
        context.getSharedPreferences("GeminiAgentPrefs", Context.MODE_PRIVATE)
            .getString("gemini_api_key", "")?.trim() ?: ""

    companion object {
        private const val TAG = "GeminiClient"
        private const val MODEL = "qwen/qwen2.5-vl-72b-instruct:free"
        private const val API_URL = "https://openrouter.ai" + "/api/v1/chat/completions"
    }

    suspend fun getNextAction(task: String, screenshot: Bitmap, isFirstTurn: Boolean): UIAction? =
        withContext(Dispatchers.IO) {
            try {
                if (isFirstTurn) {
                    return@withContext UIAction(type = "home", message = "Going to home screen first")
                }

                val response = client.newCall(buildRequest(task, screenshot)).execute()
                val bodyStr = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    Log.e(TAG, "API failed: ${response.code} - $bodyStr")
                    return@withContext UIAction(type = "error", message = "API Error: ${response.code} - $bodyStr")
                }
                parseResponse(bodyStr, screenshot.width, screenshot.height)
            } catch (e: Exception) {
                Log.e(TAG, "API exception", e)
                UIAction(type = "error", message = "Client Error: ${e.message}")
            }
        }

    private fun buildRequest(task: String, screenshot: Bitmap): Request {
        val img = bitmapToBase64(screenshot)
        val prompt = """
            You are an Android UI automation agent. Task: "$task".
            Look at the screenshot and output ONLY a single raw JSON object (no markdown, no explanation) for the next action.
            Coordinates x and y must be integers from 0 to 999 (1000x1000 grid).
            Valid formats:
            {"action":"tap","x":500,"y":500}
            {"action":"type","x":500,"y":200,"text":"hello"}
            {"action":"scroll","direction":"down"}
            {"action":"back"}
            {"action":"home"}
            {"action":"done"}
        """.trimIndent()

        val content = JsonArray().apply {
            add(JsonObject().apply { addProperty("type", "text"); addProperty("text", prompt) })
            add(JsonObject().apply { addProperty("type", "image_url"); add("image_url", JsonObject().apply { addProperty("url", "data:image/jpeg;base64,$img") }) })
        }

        val reqJson = JsonObject().apply {
            addProperty("model", MODEL)
            add("messages", JsonArray().apply { add(JsonObject().apply { addProperty("role", "user"); add("content", content) }) })
            addProperty("temperature", 0.1)
            addProperty("max_tokens", 300)
        }

        return Request.Builder()
            .url(API_URL)
            .addHeader("Authorization", "Bearer ${getApiKey()}")
            .addHeader("HTTP-Referer", "https://github.com")
            .addHeader("X-Title", "Android Agent")
            .post(reqJson.toString().toRequestBody("application/json".toMediaType()))
            .build()
    }

    private fun parseResponse(responseBody: String, width: Int, height: Int): UIAction? {
        // A 200 reply can still be a web page or an error object, so report it instead of waiting silently
        val msg = try {
            gson.fromJson(responseBody, JsonObject::class.java)
                .getAsJsonArray("choices").get(0).asJsonObject.getAsJsonObject("message")
        } catch (e: Exception) {
            null
        } ?: return UIAction(type = "error", message = "Unexpected API response: ${responseBody.take(200)}")

        return try {
            val rawText = if (msg.has("content") && !msg.get("content").isJsonNull) msg.get("content").asString else return defaultAction()

            Log.d(TAG, "AI Output: $rawText")
            val start = rawText.indexOf('{')
            val end = rawText.lastIndexOf('}')
            if (start == -1 || end == -1 || end <= start) {
                return UIAction(type = "wait", duration = 1000, isComplete = true, message = rawText)
            }

            val obj = gson.fromJson(rawText.substring(start, end + 1), JsonObject::class.java)
            when (obj.get("action")?.asString?.lowercase()) {
                "tap", "click" -> UIAction(type = "tap", x = scale(obj.get("x")?.asInt ?: 500, width), y = scale(obj.get("y")?.asInt ?: 500, height))
                "type" -> UIAction(type = "type", x = scale(obj.get("x")?.asInt ?: 500, width), y = scale(obj.get("y")?.asInt ?: 500, height), text = obj.get("text")?.asString)
                "scroll" -> UIAction(type = "scroll", direction = obj.get("direction")?.asString ?: "down")
                "back" -> UIAction(type = "back")
                "home" -> UIAction(type = "home")
                "done" -> UIAction(type = "wait", duration = 500, isComplete = true, message = "Task completed")
                else -> UIAction(type = "wait", duration = 1000, message = "Raw: $rawText")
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

    private fun defaultAction(): UIAction = UIAction(type = "wait", duration = 1500, message = "Waiting...")
}
