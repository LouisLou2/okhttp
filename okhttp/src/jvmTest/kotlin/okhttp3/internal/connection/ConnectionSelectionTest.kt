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
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.junit5.StartStop
import okhttp3.ConnectionPool
import okhttp3.OkHttpClientTestRule
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.internal.concurrent.TaskFaker
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension

class ConnectionSelectionTest {
  @RegisterExtension
  val clientTestRule = OkHttpClientTestRule()

  @StartStop
  private val server = MockWebServer()

  @Test
  fun withoutEvictionTheFirstConnectionStaysFirst() {
    assertThat(connectionsAfterBurst(maxIdleConnections = 3)).isEqualTo(listOf(0, 0, 0, 0))
  }

  @Test
  fun evictionMovesTheSlowConnectionToTheFront() {
    assertThat(connectionsAfterBurst(maxIdleConnections = 2)).isEqualTo(listOf(1, 1, 1, 1))
  }

  private fun connectionsAfterBurst(maxIdleConnections: Int): List<Int> {
    TaskFaker().use { taskFaker ->
      val pool =
        ConnectionPool(
          maxIdleConnections = maxIdleConnections,
          taskRunner = taskFaker.taskRunner,
        )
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
  }
}
