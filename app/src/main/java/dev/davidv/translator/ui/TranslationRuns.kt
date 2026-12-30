/*
 * Copyright (C) 2024 David V
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package dev.davidv.translator.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

// At most one run at a time. Call it from the scope's thread only.
internal class TranslationRuns(
  private val scope: CoroutineScope,
) {
  private enum class Kind { Replaceable, Update }

  private var kind = Kind.Replaceable
  private var job: Job? = null
  private var newestUpdate: (suspend () -> Unit)? = null

  // For a change that makes whatever is running worthless.
  fun replace(block: suspend () -> Unit) {
    cancel()
    kind = Kind.Replaceable
    job = scope.launch { block() }
  }

  // Keep the queue alive but cancel the obsolete update. Native work may still have
  // to finish, so wait for it to drain before starting just the newest input.
  fun update(block: suspend () -> Unit) {
    if (kind == Kind.Update && job?.isActive == true) {
      newestUpdate = block
      job?.cancelChildren()
      return
    }
    cancel()
    kind = Kind.Update
    newestUpdate = block
    job =
      scope.launch {
        while (true) {
          val next = newestUpdate ?: break
          newestUpdate = null
          launch { next() }.join()
        }
      }
  }

  fun cancel() {
    job?.cancel()
    newestUpdate = null
  }
}
