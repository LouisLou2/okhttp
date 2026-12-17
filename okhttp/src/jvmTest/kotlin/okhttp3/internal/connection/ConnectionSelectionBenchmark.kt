/*
 * Copyright (C) 2026 Square, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package okhttp3.internal.connection

import java.util.concurrent.TimeUnit
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.internal.concurrent.TaskFaker
import okhttp3.internal.concurrent.withLock
import okhttp3.internal.connection.ConnectionSelectionTest.RoundRobin

private const val BURST_SIZE = 6
private const val PROBES = 120
private const val FAST_MS = 1L
private const val SLOW_MS = 8L

private enum class Scenario(
  val idleLimit: Int,
) {
  KEEP_ALL(BURST_SIZE),
  FORWARD(4),
  REVERSE(4),
  KEEP_ONE(1),
}

/**
 * Run manually. Each TCP connection models one backend behind a single address. Move the slow
 * backend through every insertion position and keep its response open until the others finish.
 */
fun main() {
  val strategies =
    mapOf(
      "default" to { ConnectionSelectionStrategy.INSERTION_ORDER },
      "mru" to { byIdleTime(descending = true) },
      "fifo" to { byIdleTime(descending = false) },
      "round-robin" to { RoundRobin() },
    )
  println("scenario,strategy,slow,connection,reused,elapsedNs")
  for (scenario in Scenario.entries) {
    for (slow in 0 until BURST_SIZE) {
      for ((name, strategy) in strategies) {
        TaskFaker().use { faker ->
          val pool =
            RealConnectionPool(
              taskRunner = faker.taskRunner,
              maxIdleConnections = scenario.idleLimit,
              keepAliveDuration = 5L,
              timeUnit = TimeUnit.MINUTES,
              connectionListener = ConnectionListener.NONE,
              selectionStrategy = strategy(),
            )
          try {
            runBurst(pool, scenario, slow, name)
          } finally {
            pool.evictAll()
          }
        }
      }
    }
  }
}

private fun byIdleTime(descending: Boolean) =
  ConnectionSelectionStrategy { connections ->
    // Snapshot once under each connection's lock. Never hold two locks while comparing.
    val candidates = connections.asSequence().map { it.withLock { it.idleAtNs } to it }.toList()
    val sorted = if (descending) candidates.sortedByDescending { it.first } else candidates.sortedBy { it.first }
    sorted.map { it.second }.iterator()
  }

private fun runBurst(
  pool: RealConnectionPool,
  scenario: Scenario,
  slow: Int,
  strategy: String,
) {
  MockWebServer().use { server ->
    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          val delay = if (request.connectionIndex == slow) SLOW_MS else FAST_MS
          val response = MockResponse.Builder().headersDelay(delay, TimeUnit.MILLISECONDS)
          // Only the burst needs a body to keep the connection allocated.
          if (request.exchangeIndex == 0) response.body("abc")
          return response.build()
        }
      }
    server.start()
    val request = Request(server.url("/"))
    val client =
      OkHttpClient
        .Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(pool))
        .build()

    val burst =
      List(BURST_SIZE) { index ->
        client.newCall(request).execute().also {
          check(server.takeRequest().connectionIndex == index)
        }
      }
    val order = if (scenario == Scenario.REVERSE) burst.indices.reversed() else burst.indices
    for (i in order) {
      if (i != slow) burst[i].close()
    }
    // Clean up while the slow call is busy, then again once it becomes idle.
    repeat(BURST_SIZE - scenario.idleLimit) {
      pool.closeConnections(System.nanoTime())
    }
    burst[slow].close()
    pool.closeConnections(System.nanoTime())
    check(pool.connectionCount() == scenario.idleLimit)

    repeat(PROBES) {
      val start = System.nanoTime()
      client.newCall(request).execute().use { it.body.bytes() }
      val elapsed = System.nanoTime() - start
      val recorded = server.takeRequest()
      println("$scenario,$strategy,$slow,${recorded.connectionIndex},${recorded.exchangeIndex > 0},$elapsed")
    }
  }
}
