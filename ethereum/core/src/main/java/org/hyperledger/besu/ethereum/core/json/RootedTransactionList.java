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
package org.hyperledger.besu.ethereum.core.json;

import org.hyperledger.besu.datatypes.Hash;
import org.hyperledger.besu.ethereum.core.Transaction;

import java.util.AbstractList;
import java.util.Optional;
import java.util.RandomAccess;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

/**
 * An unmodifiable list of decoded transactions whose transactions root was hashed from the bytes
 * they were decoded from, while they were being decoded.
 */
public final class RootedTransactionList extends AbstractList<Transaction> implements RandomAccess {

  private final Transaction[] transactions;
  private final Future<Hash> transactionsRoot;

  RootedTransactionList(final Transaction[] transactions, final Future<Hash> transactionsRoot) {
    this.transactions = transactions;
    this.transactionsRoot = transactionsRoot;
  }

  @Override
  public Transaction get(final int index) {
    return transactions[index];
  }

  @Override
  public int size() {
    return transactions.length;
  }

  /**
   * The transactions root, waiting for it if it is still being hashed.
   *
   * @return the root, or empty if it could not be hashed
   */
  public Optional<Hash> transactionsRoot() {
    try {
      return Optional.of(transactionsRoot.get());
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    } catch (final ExecutionException | CancellationException e) {
      return Optional.empty();
    }
  }
}
