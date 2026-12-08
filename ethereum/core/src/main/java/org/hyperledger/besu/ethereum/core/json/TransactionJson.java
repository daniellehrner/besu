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
import org.hyperledger.besu.ethereum.core.encoding.EncodingContext;
import org.hyperledger.besu.ethereum.core.encoding.TransactionDecoder;
import org.hyperledger.besu.ethereum.core.encoding.TransactionEncoder;
import org.hyperledger.besu.ethereum.mainnet.BodyValidation;
import org.hyperledger.besu.util.HexUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;
import java.util.function.Supplier;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import com.google.common.annotations.VisibleForTesting;
import org.apache.tuweni.bytes.Bytes;

public final class TransactionJson {

  private TransactionJson() {}

  public static class BlockBodySerializer extends StdSerializer<Transaction> {

    public BlockBodySerializer() {
      super(Transaction.class);
    }

    @Override
    public void serialize(
        final Transaction value, final JsonGenerator gen, final SerializerProvider provider)
        throws IOException {
      gen.writeString(
          HexUtils.toFastHex(
              TransactionEncoder.encodeOpaqueBytes(value, EncodingContext.BLOCK_BODY), true));
    }
  }

  public static class BlockBodyDeserializer extends StdDeserializer<Transaction> {

    public BlockBodyDeserializer() {
      this(null);
    }

    public BlockBodyDeserializer(final Class<?> vc) {
      super(vc);
    }

    @Override
    public Transaction deserialize(
        final JsonParser jsonParser, final DeserializationContext context) throws IOException {
      return decode(jsonParser.getCodec().readValue(jsonParser, String.class));
    }
  }

  /**
   * Deserializes a list of transactions, each block-body encoded, decoding a long list in parallel.
   * Decoding hashes every transaction, which for a large block would otherwise run one transaction
   * at a time on the thread that reads the request.
   */
  public static class BlockBodyListDeserializer extends StdDeserializer<List<Transaction>> {

    @VisibleForTesting static final int MIN_TRANSACTIONS_TO_DECODE_IN_PARALLEL = 64;

    public BlockBodyListDeserializer() {
      super(List.class);
    }

    private static final ThreadLocal<EarlyDecoding> EARLY_DECODING = new ThreadLocal<>();

    /**
     * Reads parameters on this thread taking the transactions from an early decoding of the same
     * transactions.
     *
     * @param decoding the early decoding, or null
     * @param reading reads the parameters
     * @return what the reading returns
     * @param <T> the type of what the reading returns
     */
    public static <T> T withEarlyDecoding(final EarlyDecoding decoding, final Supplier<T> reading) {
      if (decoding == null) {
        return reading.get();
      }
      EARLY_DECODING.set(decoding);
      try {
        return reading.get();
      } finally {
        EARLY_DECODING.remove();
      }
    }

    /**
     * The early decoding the parameters read on this thread take their transactions from, to read
     * them on another thread with {@link #withEarlyDecoding}.
     *
     * @return the decoding, or null
     */
    public static EarlyDecoding currentEarlyDecoding() {
      return EARLY_DECODING.get();
    }

    /**
     * Transactions being decoded ahead of reading the parameters they are in.
     *
     * @param encoded the transactions as they are in the request
     * @param decoded the transactions, null if one could not be decoded
     */
    public record EarlyDecoding(String[] encoded, CompletableFuture<List<Transaction>> decoded) {

      private List<Transaction> decodedIfSameAs(final String[] other) {
        if (other.length != encoded.length) {
          return null;
        }
        for (int i = 0; i < other.length; i++) {
          if (!Objects.equals(other[i], encoded[i])) {
            return null;
          }
        }
        return decoded.join();
      }
    }

    /**
     * Decodes the transactions of a payload in batches, each as soon as it has been read from the
     * request, and hashes their root once the last has been read.
     */
    public static final class StreamingDecoding {
      private static final int BATCH = 16;

      private final List<String> encoded = new ArrayList<>();
      private final List<CompletableFuture<Bytes[]>> opaqueBatches = new ArrayList<>();
      private final List<CompletableFuture<Transaction[]>> decodedBatches = new ArrayList<>();
      private int batchStart;

      /**
       * Adds the next transaction of the payload.
       *
       * @param transaction the transaction as it is in the request
       */
      public void add(final String transaction) {
        encoded.add(transaction);
        if (encoded.size() - batchStart == BATCH) {
          submitBatch();
        }
      }

      /**
       * Ends the transactions of the payload.
       *
       * @return the decoding, for {@link #withEarlyDecoding}
       */
      public EarlyDecoding finish() {
        if (batchStart < encoded.size()) {
          submitBatch();
        }
        final CompletableFuture<Hash> root =
            CompletableFuture.allOf(opaqueBatches.toArray(CompletableFuture[]::new))
                .thenApplyAsync(
                    ignored -> {
                      final List<Bytes> opaque = new ArrayList<>(encoded.size());
                      for (final CompletableFuture<Bytes[]> batch : opaqueBatches) {
                        final Bytes[] bytes = batch.join();
                        if (bytes == null) {
                          throw new IllegalArgumentException("Undecodable transaction");
                        }
                        opaque.addAll(Arrays.asList(bytes));
                      }
                      return BodyValidation.transactionsRootOfOpaqueBytes(opaque);
                    },
                    ForkJoinPool.commonPool());
        final CompletableFuture<List<Transaction>> decoded =
            CompletableFuture.allOf(decodedBatches.toArray(CompletableFuture[]::new))
                .thenApply(
                    ignored -> {
                      final Transaction[] transactions = new Transaction[encoded.size()];
                      int index = 0;
                      for (final CompletableFuture<Transaction[]> batch : decodedBatches) {
                        final Transaction[] decodedBatch = batch.join();
                        if (decodedBatch == null) {
                          // decoded again when the parameters are read, which reports the failure
                          root.cancel(false);
                          return null;
                        }
                        System.arraycopy(decodedBatch, 0, transactions, index, decodedBatch.length);
                        index += decodedBatch.length;
                      }
                      return new RootedTransactionList(transactions, root);
                    });
        return new EarlyDecoding(encoded.toArray(String[]::new), decoded);
      }

      private void submitBatch() {
        final String[] batch = encoded.subList(batchStart, encoded.size()).toArray(String[]::new);
        batchStart = encoded.size();
        final CompletableFuture<Bytes[]> opaque =
            CompletableFuture.supplyAsync(() -> hexBatch(batch), ForkJoinPool.commonPool());
        opaqueBatches.add(opaque);
        decodedBatches.add(
            opaque.thenApplyAsync(StreamingDecoding::decodeBatch, ForkJoinPool.commonPool()));
      }

      private static Bytes[] hexBatch(final String[] batch) {
        final Bytes[] opaque = new Bytes[batch.length];
        try {
          for (int i = 0; i < batch.length; i++) {
            opaque[i] = Bytes.fromHexString(batch[i]);
          }
        } catch (final RuntimeException e) {
          return null;
        }
        return opaque;
      }

      private static Transaction[] decodeBatch(final Bytes[] opaque) {
        if (opaque == null) {
          return null;
        }
        final Transaction[] decoded = new Transaction[opaque.length];
        try {
          for (int i = 0; i < opaque.length; i++) {
            decoded[i] =
                TransactionDecoder.decodeOpaqueBytes(opaque[i], EncodingContext.BLOCK_BODY);
            // the root is only that of the transactions if each encodes back to its bytes
            if (!TransactionEncoder.encodeOpaqueBytes(decoded[i], EncodingContext.BLOCK_BODY)
                .equals(opaque[i])) {
              return null;
            }
          }
        } catch (final RuntimeException e) {
          return null;
        }
        return decoded;
      }
    }

    @Override
    public List<Transaction> deserialize(
        final JsonParser jsonParser, final DeserializationContext context) throws IOException {
      final String[] encoded = context.readValue(jsonParser, String[].class);
      final EarlyDecoding early = EARLY_DECODING.get();
      if (early != null) {
        final List<Transaction> decoded = early.decodedIfSameAs(encoded);
        if (decoded != null) {
          return decoded;
        }
      }
      if (encoded.length >= MIN_TRANSACTIONS_TO_DECODE_IN_PARALLEL) {
        final List<Transaction> rooted = decodeWhileHashingRoot(encoded);
        if (rooted != null) {
          return rooted;
        }
      }
      final Transaction[] decoded = new Transaction[encoded.length];
      final AtomicReference<Failure> firstFailure = new AtomicReference<>();
      final IntFunction<Transaction> decodeAt = i -> decodeAt(encoded, i, firstFailure);
      if (encoded.length >= MIN_TRANSACTIONS_TO_DECODE_IN_PARALLEL) {
        Arrays.parallelSetAll(decoded, decodeAt);
      } else {
        Arrays.setAll(decoded, decodeAt);
      }
      throwIfFailed(firstFailure);
      return new ArrayList<>(Arrays.asList(decoded));
    }

    /**
     * Decodes the transactions while their root is hashed from the bytes they are decoded from.
     *
     * @return the transactions, or null if a transaction is not valid hex, which the caller reports
     */
    private static List<Transaction> decodeWhileHashingRoot(final String[] encoded)
        throws JsonMappingException {
      final Bytes[] opaque = new Bytes[encoded.length];
      final AtomicReference<Failure> firstFailure = new AtomicReference<>();
      Arrays.parallelSetAll(opaque, i -> bytesAt(encoded, i, firstFailure));
      if (firstFailure.get() != null) {
        return null;
      }
      final ForkJoinTask<Hash> root =
          ForkJoinPool.commonPool()
              .submit(() -> BodyValidation.transactionsRootOfOpaqueBytes(Arrays.asList(opaque)));
      final Transaction[] decoded = new Transaction[encoded.length];
      // the root is only that of the transactions if each encodes back to the bytes it came from
      final AtomicBoolean encodesBack = new AtomicBoolean(true);
      Arrays.parallelSetAll(decoded, i -> decodeAt(opaque, i, firstFailure, encodesBack));
      if (firstFailure.get() != null || !encodesBack.get()) {
        root.cancel(false);
        throwIfFailed(firstFailure);
        return new ArrayList<>(Arrays.asList(decoded));
      }
      return new RootedTransactionList(decoded, root);
    }

    private static Bytes bytesAt(
        final String[] encoded, final int index, final AtomicReference<Failure> firstFailure) {
      try {
        if (encoded[index] == null) {
          throw new IllegalArgumentException("Null transaction");
        }
        return Bytes.fromHexString(encoded[index]);
      } catch (final RuntimeException e) {
        recordFailure(firstFailure, index, e);
        return null;
      }
    }

    private static Transaction decodeAt(
        final Bytes[] opaque,
        final int index,
        final AtomicReference<Failure> firstFailure,
        final AtomicBoolean encodesBack) {
      final Failure failure = firstFailure.get();
      if (failure != null && failure.index() < index) {
        return null;
      }
      try {
        final Transaction transaction =
            TransactionDecoder.decodeOpaqueBytes(opaque[index], EncodingContext.BLOCK_BODY);
        if (!TransactionEncoder.encodeOpaqueBytes(transaction, EncodingContext.BLOCK_BODY)
            .equals(opaque[index])) {
          encodesBack.set(false);
        }
        return transaction;
      } catch (final RuntimeException e) {
        recordFailure(firstFailure, index, e);
        return null;
      }
    }

    private static void throwIfFailed(final AtomicReference<Failure> firstFailure)
        throws JsonMappingException {
      final Failure failure = firstFailure.get();
      if (failure != null) {
        throw JsonMappingException.wrapWithPath(failure.cause(), List.class, failure.index());
      }
    }

    private static void recordFailure(
        final AtomicReference<Failure> firstFailure, final int index, final RuntimeException e) {
      firstFailure.accumulateAndGet(
          new Failure(index, e),
          (current, next) -> current == null || next.index() < current.index() ? next : current);
    }

    // A failure is recorded rather than thrown: an exception thrown on a pool worker reaches the
    // caller re-wrapped, and the error reported has to be the first in the list, not the first in
    // time.
    private static Transaction decodeAt(
        final String[] encoded, final int index, final AtomicReference<Failure> firstFailure) {
      final Failure failure = firstFailure.get();
      if (failure != null && failure.index() < index) {
        return null;
      }
      try {
        if (encoded[index] == null) {
          throw new IllegalArgumentException("Null transaction");
        }
        return decode(encoded[index]);
      } catch (final RuntimeException e) {
        recordFailure(firstFailure, index, e);
        return null;
      }
    }

    private record Failure(int index, RuntimeException cause) {}
  }

  private static Transaction decode(final String encoded) {
    return TransactionDecoder.decodeOpaqueBytes(
        Bytes.fromHexString(encoded), EncodingContext.BLOCK_BODY);
  }
}
