package com.unhappychoice.norimaki.infrastructure.flakytests

import com.sun.net.httpserver.HttpServer
import com.unhappychoice.norimaki.domain.model.ProjectId
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

class FlakyTestsCancellationTest : DescribeSpec({
    it("cancels the call when disposed during a response body read") {
        val bodyReadStarted = CountDownLatch(1)
        val releaseBody = CountDownLatch(1)
        val canceledCallFailed = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = """{"flaky-tests":[]}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { output ->
                output.write(body, 0, 1)
                output.flush()
                releaseBody.await()
                output.write(body, 1, body.size - 1)
            }
        }
        server.start()
        val localUrl = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
        val httpClient = OkHttpClient.Builder().readTimeout(30, SECONDS).addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url(localUrl).build())
        }.eventListener(object : EventListener() {
            override fun responseBodyStart(call: Call) {
                bodyReadStarted.countDown()
            }

            override fun callFailed(call: Call, ioe: IOException) {
                if (call.isCanceled()) canceledCallFailed.countDown()
            }
        }).build()
        val observer = FlakyTestsClient("token", httpClient).fetch(ProjectId("github", "org", "repo")).test()

        try {
            bodyReadStarted.await(5, SECONDS) shouldBe true
            observer.dispose()

            canceledCallFailed.await(5, SECONDS) shouldBe true
            observer.assertEmpty()
        } finally {
            observer.dispose()
            releaseBody.countDown()
            server.stop(0)
            httpClient.connectionPool.evictAll()
        }
    }
})
