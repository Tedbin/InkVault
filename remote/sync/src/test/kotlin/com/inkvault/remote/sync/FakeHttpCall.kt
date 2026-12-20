package com.inkvault.remote.sync

import com.inkvault.remote.core.HttpBytesResponse
import com.inkvault.remote.core.HttpCall
import com.inkvault.remote.core.HttpResponse
import com.inkvault.remote.core.HttpStreamResponse
import java.io.IOException

/** Scripted HttpCall: enqueue responses, then assert on the recorded requests. */
class FakeHttpCall : HttpCall {
    data class Recorded(val method: String, val url: String, val headers: Map<String, String>, val body: String?)

    val requests = mutableListOf<Recorded>()
    private val textQueue = ArrayDeque<HttpResponse>()
    private val bytesQueue = ArrayDeque<HttpBytesResponse>()
    private val streamQueue = ArrayDeque<HttpStreamResponse>()

    val last: Recorded get() = requests.last()

    fun enqueue(response: HttpResponse): Unit {
        textQueue += response
    }

    fun enqueueBytes(response: HttpBytesResponse): Unit {
        bytesQueue += response
    }

    fun enqueueStream(response: HttpStreamResponse): Unit {
        streamQueue += response
    }

    override fun request(method: String, url: String, headers: Map<String, String>, body: String?): HttpResponse {
        requests += Recorded(method, url, headers, body)
        return textQueue.removeFirstOrNull() ?: throw IOException("no queued text response")
    }

    override fun requestBytes(
        method: String,
        url: String,
        headers: Map<String, String>,
        maxBytes: Long,
    ): HttpBytesResponse {
        requests += Recorded(method, url, headers, null)
        return bytesQueue.removeFirstOrNull() ?: throw IOException("no queued bytes response")
    }

    override fun requestStream(
        method: String,
        url: String,
        headers: Map<String, String>,
    ): HttpStreamResponse {
        requests += Recorded(method, url, headers, null)
        return streamQueue.removeFirstOrNull() ?: throw IOException("no queued stream response")
    }
}
