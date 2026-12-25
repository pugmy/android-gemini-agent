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
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val gson = Gson()

    private val toolsArray: JsonArray by lazy {
        fun makeTool(name: String, description: String, props: JsonObject, requiredList: List<String>): JsonObject {
            val parameters = JsonObject().apply {
                addProperty("type", "object")
                add("properties", props)
                if (requiredList.isNotEmpty()) {
                    add("required", JsonArray().apply { requiredList.forEach { add(it) } })
                }
            }
            val functionObj = JsonObject().apply {
                addProperty("name", name)
                addProperty("description", description)
                add("parameters", parameters)
            }
            return JsonObject().apply {
                addProperty("type", "function")
                add("function", functionObj)
            }
        }

        val clickAt = makeTool(
            "click_at",
            "Clicks at a specific coordinate on the screen. The x and y values are based on a 1000x1000 grid (0-999).",
            JsonObject().apply {
                add("x", JsonObject().apply { addProperty("type", "integer"); addProperty("description", "x-coordinate (0-999)") })
                add("y", JsonObject().apply { addProperty("type", "integer"); addProperty("description", "y-coordinate (0-999)") })
            },
            listOf("x", "y")
        )

        val typeTextAt = makeTool(
            "type_text_at",
            "Types text at a specific coordinate. x and y are based on a 1000x1000 grid (0-999).",
            JsonObject().apply {
                add("x", JsonObject().apply { addProperty("type", "integer"); addProperty("description", "x-coordinate (0-999)") })
                add("y", JsonObject().apply { addProperty("type", "integer"); addProperty("description", "y-coordinate (0-999)") })
                add("text", JsonObject().apply { addProperty("type", "string"); addProperty("description", "The text to input") })
            },
            listOf("x", "y", "text")
        )

        val scrollDocument = makeTool(
            "scroll_document",
            "Scrolls the entire screen in a specified direction.",
            JsonObject().apply {
                add("direction", JsonObject().apply { addProperty("type", "string"); addProperty("description", "'up', 'down', 'left', or 'right'") })
            },
            listOf("direction")
        )

        val goBack = makeTool(
            "go_back",
            "Navigates to the previous screen or page.",
            JsonObject(),
            emptyList()
        )

        val search = makeTool(
            "search",
            "Navigates to the home screen to start a new task.",
            JsonObject(),
            emptyList()
        )

        val navigate = makeTool(
            "navigate",
            "Navigates the browser directly to the specified URL.",
            JsonObject().apply {
                add("url", JsonObject().apply { addProperty("type", "string"); addProperty("description", "The URL to navigate to") })
            },
            listOf("url")
        )

        JsonArray().apply {
            add(clickAt)
            add(typeTextAt)
            add(scrollDocument)
            add(goBack)
            add(search)
            add(navigate)
        }
    }

    private fun getApiKey(): String {
        val prefs = context.getSharedPreferences("GeminiAgentPrefs", Context.MODE_PRIVATE)
        return prefs.getString("gemini_api_key", "")?.trim() ?: ""
    }

    companion object {
        private const val TAG = "GeminiClient"
        private const val MODEL = "meta-llama/llama-4-scout-17b-16e-instruct"
        private const val API_URL = "https://groq.com"
    }

    suspend fun getNextAction(task: String, screenshot: Bitmap, isFirstTurn: Boolean): UIAction? {
        return withContext(Dispatchers.IO) {
            try {
                val request = buildRequest(task, screenshot, isFirstTurn)
                val response = client.newCall(request).execute()

                if (!response.isSuccessful) {
                    val errorBody = response.body?.string() ?: "Unknown error"
                    Log.e(TAG, "API request failed: ${response.code} - $errorBody")
                    return@withContext UIAction(
                        type = "error",
                        message = "API Error: ${response.code} - $errorBody"
                    )
                }

                val responseBody = response.body?.string()
                Log.d(TAG, "Raw Response: $responseBody")

                parseResponse(responseBody)
            } catch (e: Exception) {
                Log.e(TAG, "Error calling Groq API", e)
                return@withContext UIAction(
                    type = "error",
                    message = "Client Error: ${e.message}"
                )
            }
        }
    }

    private fun buildRequest(task: String, screenshot: Bitmap, isFirstTurn: Boolean): Request {
        val imageBase64 = bitmapToBase64(screenshot)

        val prompt = if (isFirstTurn) {
            "You are an Android automation agent. Execute this task: $task. Always use one of the provided tools to interact with the screen. Coordinates x and y must be integers from 0 to 999 based on a 1000x1000 grid. If the task is already finished, reply with plain text saying Done."
        } else {
            "Continue the task: $task. What is the next action? Use one of the provided tools. Coordinates x and y must be integers from 0 to 999. If the task is complete, reply with plain text saying Done."
        }

        val contentArray = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("type", "text")
                addProperty("text", prompt)
            })
            add(JsonObject().apply {
                addProperty("type", "image_url")
                add("image_url", JsonObject().apply {
                    addProperty("url", "data:image/jpeg;base64,$imageBase64")
                })
            })
        }

        val messagesArray = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("role", "user")
                add("content", contentArray)
            })
        }

        val requestBody = JsonObject().apply {
            addProperty("model", MODEL)
            add("messages", messagesArray)
            add("tools", toolsArray)
            addProperty("tool_choice", "auto")
            addProperty("temperature", 0.1)
            addProperty("max_tokens", 1000)
        }

        val body = requestBody.toString()
            .toRequestBody("application/json".toMediaType())

        val apiKey = getApiKey()
        return Request.Builder()
            .url(API_URL)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .post(body)
            .build()
    }

    private fun parseResponse(responseBody: String?): UIAction? {
        if (responseBody == null) return null

        try {
            val jsonResponse = gson.fromJson(responseBody, JsonObject::class.java)
            val choices = jsonResponse.getAsJsonArray("choices")
            if (choices == null || choices.size() == 0) {
                Log.e(TAG, "No choices in response")
                return null
            }

            val message = choices[0].asJsonObject.getAsJsonObject("message")
            val toolCalls = message.getAsJsonArray("tool_calls")

            if (toolCalls == null || toolCalls.size() == 0) {
                val text = if (message.has("content") && !message.get("content").isJsonNull) {
                    message.get("content").asString
                } else null

                if (text != null) {
                    Log.d(TAG, "Model response (text): $text")
                    return UIAction(
                        type = "wait",
                        duration = 500,
                        isComplete = true,
                        message = text
                    )
                }

                Log.e(TAG, "No tool calls or text in response")
                return createDefaultAction()
            }

            val firstCall = toolCalls[0].asJsonObject
            val functionObj = firstCall.getAsJsonObject("function")
            val functionName = functionObj.get("name").asString
            val argsString = functionObj.get("arguments").asString
            val args = gson.fromJson(argsString, JsonObject::class.java)

            Log.d(TAG, "Model response (function): $functionName with args: $args")

            return when (functionName) {
                "click_at" -> UIAction(
                    type = "tap",
                    x = denormalizeCoord(args.get("x")?.asInt ?: 0, 1080),
                    y = denormalizeCoord(args.get("y")?.asInt ?: 0, 2400)
                )
                "type_text_at" -> UIAction(
                    type = "type",
                    x = denormalizeCoord(args.get("x")?.asInt ?: 0, 1080),
