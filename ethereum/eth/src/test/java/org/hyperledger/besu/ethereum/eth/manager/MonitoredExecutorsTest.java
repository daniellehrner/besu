/*
 * Copyright contributors to Besu.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package org.hyperledger.besu.ethereum.eth.manager;

import static org.assertj.core.api.Assertions.assertThat;

import org.hyperledger.besu.metrics.noop.NoOpMetricsSystem;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;

import org.junit.jupiter.api.Test;

class MonitoredExecutorsTest {

  @Test
  void aPoolKeepingThreadsRunsItsTasksOnTheThreadsItStarted() {
    final ExecutorService pool =
        MonitoredExecutors.newFixedThreadPoolKeepingThreads("test", 2, new NoOpMetricsSystem());
    try {
      // idle threads that time out would make a pool used now and then start one per task
      assertThat(((ThreadPoolExecutor) pool).allowsCoreThreadTimeOut()).isFalse();

      final Set<String> threads = ConcurrentHashMap.newKeySet();
      for (int i = 0; i < 10; i++) {
        CompletableFuture.runAsync(() -> threads.add(Thread.currentThread().getName()), pool)
            .join();
      }
      assertThat(threads).hasSizeLessThanOrEqualTo(2);
    } finally {
      pool.shutdownNow();
    }
  }
}
