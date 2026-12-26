package com.swissdark.launcher.data

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/** For endpoints that only answer browsers. */
internal const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"

/**
 * Runs [req] and [read]s the response on OkHttp's own threads, never the caller's. Cancelling the
 * coroutine cancels the call. Network failures throw IOException.
 */
private suspend fun <T> OkHttpClient.await(req: Request, read: (Response) -> T): T {
    val call = newCall(req)
    return suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resumeWith(Result.failure(e))
            override fun onResponse(call: Call, response: Response) = cont.resumeWith(runCatching { response.use(read) })
        })
    }
}

/** Status code and body text. */
internal suspend fun OkHttpClient.fetch(req: Request): Pair<Int, String> = await(req) { it.code to it.body?.string().orEmpty() }

/** The body; a status other than 2xx throws IOException too. */
internal suspend fun OkHttpClient.fetchBytes(req: Request): ByteArray = await(req) {
    if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
    it.body?.bytes() ?: throw IOException("empty")
}
