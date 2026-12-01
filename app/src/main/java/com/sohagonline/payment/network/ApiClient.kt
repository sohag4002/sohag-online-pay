package com.sohagonline.payment.network

import android.content.Context
import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.sohagonline.payment.data.AppPrefs
import okhttp3.ConnectionPool
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.StringReader
import java.util.concurrent.TimeUnit

class ApiClient private constructor(private val context: Context) {

    // Fresh connections (avoid dead pooled sockets after phone screen turns off)
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    companion object {
        private const val TAG = "ApiClient"

        @Volatile
        private var instance: ApiClient? = null

        fun getInstance(context: Context): ApiClient {
            return instance ?: synchronized(this) {
                instance ?: ApiClient(context.applicationContext).also { instance = it }
            }
        }
    }

    data class ApiResponse(
        val isSuccess: Boolean,
        val statusCode: String,
        val message: String
    )

    /**
     * Resilient JSON response parser that extracts the valid JSON object
     * even if Debugbar scripts, HTML or whitespaces are appended by the server.
     */
    private fun parseJsonResponse(rawBody: String): Pair<String, String> {
        return try {
            val trimmed = rawBody.trim()
            val startIndex = trimmed.indexOf('{')
            val endIndex = trimmed.lastIndexOf('}')
            val cleanJson = if (startIndex != -1 && endIndex != -1 && endIndex > startIndex) {
                trimmed.substring(startIndex, endIndex + 1)
            } else {
                trimmed
            }

            val reader = JsonReader(StringReader(cleanJson)).apply {
                isLenient = true
            }
            val element = JsonParser.parseReader(reader)
            if (element.isJsonObject) {
                val json = element.asJsonObject
                val status = json.get("status")?.asString ?: "0"
                val msg = json.get("message")?.asString ?: ""
                Pair(status, msg)
            } else {
                Pair("0", cleanJson)
            }
        } catch (e: Exception) {
            Log.e(TAG, "parseJsonResponse error: ${e.message}", e)
            Pair("0", rawBody)
        }
    }

    /**
     * Connect and authenticate device with the server.
     * Endpoint: /api/device-connect
     */
    fun connectDevice(serverUrl: String, userEmail: String, deviceKey: String): ApiResponse {
        return try {
            val ip = IpHelper.getDeviceIp(client)
            val cleanUrl = "${serverUrl.trimEnd('/')}/api/device-connect"

            val formBody = FormBody.Builder()
                .add("user_email", userEmail)
                .add("device_key", deviceKey)
                .add("device_ip", ip)
                .build()

            val request = Request.Builder()
                .url(cleanUrl)
                .post(formBody)
                .header("User-Agent", "SohagOnlinePayment-Android/1.0")
                .build()

            client.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                Log.d(TAG, "deviceConnect Response: $body")

                if (response.isSuccessful && body.isNotBlank()) {
                    val (status, msg) = parseJsonResponse(body)
                    ApiResponse(
                        isSuccess = (status == "1"),
                        statusCode = status,
                        message = msg
                    )
                } else {
                    ApiResponse(false, "0", "HTTP Error: ${response.code}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Connection failed: ${e.message}", e)
            ApiResponse(false, "0", e.message ?: "Connection error")
        }
    }

    /**
     * Send incoming SMS to the server.
     * Endpoint: /api/add-data
     */
    fun sendSms(address: String, message: String): ApiResponse {
        val prefs = AppPrefs(context)
        if (!prefs.isConfigured()) {
            return ApiResponse(false, "0", "App is not configured with Server URL, Email, or Device Key")
        }

        return try {
            val ip = IpHelper.getFastIp()
            val cleanUrl = "${prefs.serverUrl.trimEnd('/')}/api/add-data"

            val formBody = FormBody.Builder()
                .add("user_email", prefs.userEmail)
                .add("device_key", prefs.deviceKey)
                .add("device_ip", ip)
                .add("address", address.trim())
                .add("message", message.trim())
                .build()

            val request = Request.Builder()
                .url(cleanUrl)
                .post(formBody)
                .header("User-Agent", "SohagOnlinePayment-Android/1.0")
                .build()

            var lastException: Exception? = null
            for (attempt in 1..2) {
                try {
                    client.newCall(request).execute().use { response ->
                        val body = response.body?.string() ?: ""
                        Log.d(TAG, "addMessage Response for $address (attempt $attempt): $body")

                        if (response.isSuccessful && body.isNotBlank()) {
                            val (status, msg) = parseJsonResponse(body)
                            val isSuccess = (status == "1")
                            return ApiResponse(isSuccess, status, msg)
                        } else {
                            return ApiResponse(false, "0", "HTTP Error: ${response.code}")
                        }
                    }
                } catch (e: Exception) {
                    lastException = e
                    Log.w(TAG, "Attempt $attempt failed for $address: ${e.message}")
                    if (attempt == 1) {
                        try { Thread.sleep(300) } catch (_: InterruptedException) {}
                    }
                }
            }
            ApiResponse(false, "0", lastException?.message ?: "Network error")
        } catch (e: Exception) {
            Log.e(TAG, "Send SMS failed: ${e.message}", e)
            ApiResponse(false, "0", e.message ?: "Network error")
        }
    }
}
