package com.nuvio.tv.core.network

import okhttp3.RequestBody
import okio.BufferedSink

// OkHttp may replay a POST after "503, Retry-After: 0" even when connection retries are disabled.
internal fun RequestBody.asOneShot(): RequestBody = object : RequestBody() {
    override fun contentType() = this@asOneShot.contentType()
    override fun contentLength() = this@asOneShot.contentLength()
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) = this@asOneShot.writeTo(sink)
}
