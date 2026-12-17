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

import okhttp3.internal.OkHttpInternalApi

/**
 * Orders candidates for a single pool lookup. Lookups may run concurrently. Implementations
 * must not mutate the pool or retain connections between lookups.
 *
 * The pool checks eligibility under each connection's lock and verifies health before reuse.
 */
@OkHttpInternalApi
internal fun interface ConnectionSelectionStrategy {
  fun order(connections: Iterator<RealConnection>): Iterator<RealConnection>

  companion object {
    val INSERTION_ORDER = ConnectionSelectionStrategy { it }
  }
}
