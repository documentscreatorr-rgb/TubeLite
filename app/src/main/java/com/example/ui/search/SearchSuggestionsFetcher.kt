package com.example.ui.search

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

object SearchSuggestionsFetcher {

    suspend fun fetchSuggestions(query: String, limit: Int = 10): List<String> =
        withContext(Dispatchers.IO) {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return@withContext emptyList()
            val encoded = Uri.encode(trimmed)
            val endpoint = "https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&q=$encoded"
            val conn = (runCatching { URL(endpoint).openConnection() as? HttpURLConnection }.getOrNull())
                ?: return@withContext emptyList()
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = 3500
                conn.readTimeout = 3500
                conn.setRequestProperty("Accept", "application/json")
                if (conn.responseCode !in 200..299) return@withContext emptyList()
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = JSONArray(body)
                if (root.length() < 2) return@withContext emptyList()
                val suggestions = root.optJSONArray(1) ?: return@withContext emptyList()
                val out = ArrayList<String>(minOf(suggestions.length(), limit))
                for (i in 0 until suggestions.length()) {
                    val value = suggestions.optString(i).trim()
                    if (value.isNotBlank()) out.add(value)
                    if (out.size >= limit) break
                }
                out
            } catch (_: Exception) {
                emptyList()
            } finally {
                conn.disconnect()
            }
        }
}
