/*
 * Copyright contributors to Hyperledger Besu.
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
package org.hyperledger.besu.ethereum.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.hyperledger.besu.datatypes.Address;
import org.hyperledger.besu.datatypes.GWei;
import org.hyperledger.besu.datatypes.TransactionType;
import org.hyperledger.besu.ethereum.mainnet.MainnetBlockHeaderFunctions;
import org.hyperledger.besu.ethereum.rlp.BytesValueRLPInput;
import org.hyperledger.besu.ethereum.rlp.BytesValueRLPOutput;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.tuweni.bytes.Bytes;
import org.apache.tuweni.units.bigints.UInt64;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

public class BlockSizeTest {

  static final Map<Block, Bytes> blocksAndRlp = new HashMap<>();

  @BeforeAll
  public static void before() {
    BlockchainSetupUtil.forMainnet()
        .getBlocks()
        .forEach(
            b -> {
              final BytesValueRLPOutput out = new BytesValueRLPOutput();
              b.writeTo(out);
              blocksAndRlp.put(b, out.encoded());
            });
  }

  @Test
  public void blocksReadFromRlpShouldReturnCorrectSize() {
    blocksAndRlp.forEach(
        (b, r) -> {
          final BytesValueRLPInput rlp = new BytesValueRLPInput(r, false);
          final Block block = Block.readFrom(rlp, new MainnetBlockHeaderFunctions());
          assertThat(block.getSize()).isEqualTo(r.size());
        });
  }

  @Test
  public void blocksInstantiatedWithoutLengthShouldReturnCorrectSize() {
    blocksAndRlp.forEach(
        (b, r) -> {
          final Block block = new Block(b.getHeader(), b.getBody());
          assertThat(block.getSize()).isEqualTo(r.size());
        });
  }

  @Test
  public void sizeOfTypedTransactionsAndWithdrawalsMatchesTheEncoding() {
    final BlockDataGenerator generator = new BlockDataGenerator(1);
    final List<Transaction> transactions = new ArrayList<>();
    for (final TransactionType type :
        List.of(
            TransactionType.FRONTIER,
            TransactionType.ACCESS_LIST,
            TransactionType.EIP1559,
            TransactionType.BLOB)) {
      for (int i = 0; i < 5; i++) {
        transactions.add(generator.transaction(type));
      }
    }
    // payloads whose length takes one, two and three bytes in their length prefixes
    for (final int payloadSize : List.of(10, 200, 70_000)) {
      transactions.add(generator.transaction(TransactionType.EIP1559, Bytes.random(payloadSize)));
      transactions.add(generator.transaction(TransactionType.FRONTIER, Bytes.random(payloadSize)));
    }
    final List<Withdrawal> withdrawals =
        List.of(
            new Withdrawal(
                UInt64.ONE, UInt64.valueOf(2), Address.fromHexString("0x01"), GWei.of(3)));

    for (final Optional<List<Withdrawal>> maybeWithdrawals :
        List.of(Optional.<List<Withdrawal>>empty(), Optional.of(withdrawals))) {
      for (final List<Transaction> blockTransactions :
          List.of(List.<Transaction>of(), transactions.subList(0, 1), transactions)) {
        final Block block =
            new Block(
                generator.header(), new BlockBody(blockTransactions, List.of(), maybeWithdrawals));
        assertThat(block.getSize()).isEqualTo(block.toRlp().size());
      }
    }
  }
}
