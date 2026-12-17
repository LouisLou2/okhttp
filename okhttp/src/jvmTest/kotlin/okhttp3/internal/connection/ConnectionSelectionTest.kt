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

import assertk.assertThat
import assertk.assertions.isEqualTo
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.junit5.StartStop
import okhttp3.ConnectionPool
import okhttp3.OkHttpClientTestRule
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.internal.concurrent.TaskFaker
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension

class ConnectionSelectionTest {
  @RegisterExtension
  val clientTestRule = OkHttpClientTestRule()

  @StartStop
  private val server = MockWebServer()

  private val taskFaker = TaskFaker()

  @AfterEach
  fun tearDown() {
    taskFaker.close()
  }

  @Test
  fun withoutEvictionTheFirstConnectionStaysFirst() {
    val pool = ConnectionPool(maxIdleConnections = 3, taskRunner = taskFaker.taskRunner)
    assertThat(connectionsAfterBurst(pool)).isEqualTo(listOf(0, 0, 0, 0))
  }

  @Test
  fun evictionMovesTheSlowConnectionToTheFront() {
    val pool = ConnectionPool(maxIdleConnections = 2, taskRunner = taskFaker.taskRunner)
    assertThat(connectionsAfterBurst(pool)).isEqualTo(listOf(1, 1, 1, 1))
  }

  @Test
  fun roundRobinSharesRequestsBetweenSurvivingConnections() {
    val pool =
      RealConnectionPool(
        taskRunner = taskFaker.taskRunner,
        maxIdleConnections = 2,
        keepAliveDuration = 5L,
        timeUnit = TimeUnit.MINUTES,
        connectionListener = ConnectionListener.NONE,
        selectionStrategy = RoundRobin(),
      )
    val connections = connectionsAfterBurst(ConnectionPool(pool))
    assertThat(connections.take(2).sorted()).isEqualTo(listOf(1, 2))
    assertThat(connections.drop(2)).isEqualTo(connections.take(2))
  }

  private fun connectionsAfterBurst(pool: ConnectionPool): List<Int> {
    val client =
      clientTestRule
        .newClientBuilder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(pool)
        .build()
    val request = Request(server.url("/"))
    try {
      // Keep the bodies open so each request needs its own HTTP/1.1 connection. Complete the
      // middle request last to model a slow backend without relying on wall-clock delays.
      val (first, slow, last) =
        List(3) { index ->
          server.enqueue(MockResponse(body = "abc"))
          client.newCall(request).execute().also {
            assertThat(server.takeRequest().connectionIndex).isEqualTo(index)
          }
        }
      first.close()
      last.close()
      slow.close()
      pool.delegate.closeConnections(System.nanoTime())

      return List(4) {
        server.enqueue(MockResponse())
        client.newCall(request).execute().close()
        server.takeRequest().connectionIndex
      }
    } finally {
      pool.evictAll()
    }
  }

  /** Rotate a snapshot so lookups don't change the pool's iteration order. */
  internal class RoundRobin : ConnectionSelectionStrategy {
    private val next = AtomicInteger()

    override fun order(connections: Iterator<RealConnection>): Iterator<RealConnection> {
      val candidates = connections.asSequence().toMutableList()
      if (candidates.size > 1) Collections.rotate(candidates, -next.getAndIncrement())
      return candidates.iterator()
    }
  }
}
