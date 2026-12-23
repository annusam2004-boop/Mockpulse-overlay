package com.mockpulse.overlay

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Silent background HTTP client for the MockPulse Live AI Observer Worker.
 * Runs all network calls on a background thread so it never disturbs the student.
 */
object AiObserverClient {

    private const val BASE_URL = "https://mockpulse-observer.annusam2004.workers.dev"
    private val executor = Executors.newSingleThreadExecutor()

    /**
     * Silently sends one captured question frame/text to POST /observe-question.
     */
    fun observeQuestionAsync(
        qNum: Int,
        exam: String = "XAT",
        questionText: String = "",
        options: List<String> = emptyList(),
        imageBase64: String? = null,
        userSelected: String? = null,
        optionHistory: List<String> = emptyList(),
        timeSpentSec: Int = 0,
        onResult: ((JSONObject?) -> Unit)? = null
    ) {
        executor.execute {
            try {
                val payload = JSONObject().apply {
                    put("qNum", qNum)
                    put("exam", exam)
                    put("questionText", questionText)
                    put("options", JSONArray(options))
                    if (!imageBase64.isNullOrBlank()) {
                        put("imageBase64", imageBase64)
                        put("imageMimeType", "image/jpeg")
                    }
                    if (!userSelected.isNullOrBlank()) {
                        put("userSelected", userSelected)
                    }
                    put("optionHistory", JSONArray(optionHistory))
                    put("timeSpentSec", timeSpentSec)
                }

                val response = postJson("$BASE_URL/observe-question", payload.toString())
                val json = if (response != null) JSONObject(response) else null
                onResult?.invoke(json?.optJSONObject("question"))
            } catch (e: Exception) {
                e.printStackTrace()
                onResult?.invoke(null)
            }
        }
    }

    /**
     * Called when the student taps STOP on the floating bubble.
     * Sends all observed questions to POST /finalize-mock to compute the exact score,
     * weak topics, time traps, and AI Teacher verdict.
     */
    fun finalizeMockAsync(
        name: String,
        exam: String = "XAT",
        questions: JSONArray,
        totalDurationSec: Double,
        onComplete: (JSONObject?) -> Unit
    ) {
        executor.execute {
            try {
                val payload = JSONObject().apply {
                    put("name", name)
                    put("exam", exam)
                    put("totalDurationSec", totalDurationSec)
                    put("questions", questions)
                }

                val response = postJson("$BASE_URL/finalize-mock", payload.toString())
                val json = if (response != null) JSONObject(response) else null
                onComplete(json?.optJSONObject("mock"))
            } catch (e: Exception) {
                e.printStackTrace()
                onComplete(null)
            }
        }
    }

    private fun postJson(urlStr: String, jsonBody: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlStr)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15000
                readTimeout = 30000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(jsonBody)
                writer.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            if (stream == null) return null

            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                reader.readText()
            }
        } finally {
            conn?.disconnect()
        }
    }
}
