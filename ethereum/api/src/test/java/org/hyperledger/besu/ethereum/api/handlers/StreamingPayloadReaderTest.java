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
package org.hyperledger.besu.ethereum.api.handlers;

import static org.assertj.core.api.Assertions.assertThat;

import org.hyperledger.besu.ethereum.core.BlockDataGenerator;
import org.hyperledger.besu.ethereum.core.Transaction;
import org.hyperledger.besu.ethereum.core.encoding.EncodingContext;
import org.hyperledger.besu.ethereum.core.encoding.TransactionEncoder;
import org.hyperledger.besu.ethereum.core.json.TransactionJson.BlockBodyListDeserializer.EarlyDecoding;
import org.hyperledger.besu.ethereum.mainnet.BodyValidation;

import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.handler.BodyHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StreamingPayloadReaderTest {

  private final BlockDataGenerator gen = new BlockDataGenerator();

  @ParameterizedTest
  @ValueSource(ints = {1, 7, 100, 4096, 1 << 20})
  void decodesThePayloadTransactionsWhateverTheChunks(final int chunkSize) throws Exception {
    final List<Transaction> transactions = transactions(70);
    final String body =
        "{\"jsonrpc\":\"2.0\",\"method\":\"engine_newPayloadV4\",\"params\":[{\"baseFeePerGas\":\"0x7\","
            + "\"logsBloom\":\"0x00\",\"transactions\":"
            + encoded(transactions)
            + ",\"withdrawals\":[{\"index\":\"0x1\",\"amount\":\"0x2\"}]},"
            + "[\"0x01\"],\"0x02\",[[\"0x03\"]]],\"id\":1}";

    final Optional<EarlyDecoding> decoding = read(body, chunkSize);

    assertThat(decoding).isPresent();
    assertThat(decoding.get().encoded()).containsExactlyElementsOf(hexes(transactions));
    final List<Transaction> decoded = decoding.get().decoded().join();
    assertThat(decoded)
        .extracting(Transaction::getHash)
        .containsExactlyElementsOf(transactions.stream().map(Transaction::getHash).toList());
    assertThat(BodyValidation.transactionsRoot(decoded))
        .isEqualTo(BodyValidation.transactionsRoot(new ArrayList<>(transactions)));
    assertThat(parsed(body, chunkSize)).contains(new JsonObject(body).getMap());
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 3, 64})
  void parsesTheRequestAsVertxDoes(final int chunkSize) throws Exception {
    final String body =
        " {\"jsonrpc\":\"2.0\",\"method\":\"engine_newPayloadV4\",\"params\":[{\"transactions\":"
            + encoded(transactions(3))
            + ",\"withdrawals\":[],\"extra\":{},\"flags\":[true,false,null,{\"a\":[[]]}]},"
            + "[\"0x01\"],\"0x02\",[]],\"id\":12345678901,\"small\":-7,"
            + "\"big\":123456789012345678901234567890} \n";

    final Optional<Map<String, Object>> parsed = parsed(body, chunkSize);

    assertThat(parsed).contains(new JsonObject(body).getMap());
    assertThat(parsed.get().get("id")).isInstanceOf(Long.class);
    assertThat(parsed.get().get("small")).isInstanceOf(Integer.class);
    assertThat(parsed.get().get("big")).isInstanceOf(BigInteger.class);
  }

  @Test
  void leavesARequestWithARepeatedFieldToTheWholeParse() throws Exception {
    final String body =
        "{\"method\":\"engine_newPayloadV4\",\"params\":[{\"transactions\":"
            + encoded(transactions(3))
            + ",\"a\":\"0x1\",\"a\":\"0x2\"}],\"id\":1}";

    assertThat(parsed(body, 64)).isEmpty();
    assertThat(read(body, 64)).isPresent();
  }

  @Test
  void leavesARequestWithAFractionToTheWholeParse() throws Exception {
    final String body =
        "{\"method\":\"engine_newPayloadV4\",\"params\":[{\"transactions\":"
            + encoded(transactions(3))
            + "}],\"id\":1.5}";

    assertThat(parsed(body, 64)).isEmpty();
    assertThat(read(body, 64)).isPresent();
  }

  @Test
  void leavesARequestFollowedByMoreToTheWholeParse() throws Exception {
    final String body =
        "{\"method\":\"engine_newPayloadV4\",\"params\":[{\"transactions\":"
            + encoded(transactions(3))
            + "}],\"id\":1} {}";

    assertThat(parsed(body, 64)).isEmpty();
  }

  @Test
  void leavesAnUnfinishedRequestToTheWholeParse() throws Exception {
    final String body =
        "{\"method\":\"engine_newPayloadV4\",\"params\":[{\"transactions\":"
            + encoded(transactions(3))
            + "}],\"id\":1";

    assertThat(parsed(body, 64)).isEmpty();
  }

  @Test
  void ignoresAPayloadWhoseMethodComesAfterItsParameters() throws Exception {
    final String body =
        "{\"params\":[{\"transactions\":"
            + encoded(transactions(3))
            + "}],\"method\":\"engine_newPayloadV4\",\"id\":1}";

    assertThat(read(body, 64)).isEmpty();
    assertThat(parsed(body, 64)).isEmpty();
  }

  @Test
  void ignoresOtherMethods() throws Exception {
    final String body =
        "{\"method\":\"engine_getPayloadV4\",\"params\":[{\"transactions\":"
            + encoded(transactions(3))
            + "}],\"id\":1}";

    assertThat(read(body, 64)).isEmpty();
    assertThat(parsed(body, 64)).isEmpty();
  }

  @Test
  void ignoresTransactionsThatAreNotStrings() throws Exception {
    final String body =
        "{\"method\":\"engine_newPayloadV4\",\"params\":[{\"transactions\":[\"0x01\",7]}],\"id\":1}";

    assertThat(read(body, 64)).isEmpty();
  }

  @Test
  void leavesUndecodableTransactionsToTheParameters() throws Exception {
    final String body =
        "{\"method\":\"engine_newPayloadV4\",\"params\":[{\"transactions\":[\"0x01\",\"0xzz\"]}],\"id\":1}";

    final Optional<EarlyDecoding> decoding = read(body, 64);

    assertThat(decoding).isPresent();
    assertThat(decoding.get().decoded().join()).isNull();
  }

  @Test
  void ignoresABodyThatIsNotJson() throws Exception {
    assertThat(read("{\"method\":\"engine_newPayloadV4\",\"params\":[{\"transactions\":[\"0x", 64))
        .isEmpty();
  }

  @Test
  void handsTheBodyAndTheDecodingToTheRoute() throws Exception {
    final List<Transaction> transactions = transactions(200);
    final String body =
        "{\"jsonrpc\":\"2.0\",\"method\":\"engine_newPayloadV4\",\"params\":[{\"transactions\":"
            + encoded(transactions)
            + "}],\"id\":1}";
    final Vertx vertx = Vertx.vertx();
    try {
      final Router router = Router.router(vertx);
      router.route().handler(StreamingPayloadReader.handler(10_000_000, request -> true));
      router.route().handler(BodyHandler.create());
      final CompletableFuture<String> seenBody = new CompletableFuture<>();
      final CompletableFuture<EarlyDecoding> seenDecoding = new CompletableFuture<>();
      final CompletableFuture<Map<String, Object>> seenRequest = new CompletableFuture<>();
      router
          .post("/")
          .handler(
              ctx -> {
                seenBody.complete(ctx.body().asString());
                seenDecoding.complete(ctx.get(StreamingPayloadReader.EARLY_DECODING));
                seenRequest.complete(ctx.get(StreamingPayloadReader.PARSED_REQUEST));
                ctx.response().end("{}");
              });
      final HttpServer server =
          vertx
              .createHttpServer()
              .requestHandler(router)
              .listen(0)
              .toCompletionStage()
              .toCompletableFuture()
              .get();
      final HttpClient client = HttpClient.newHttpClient();
      final HttpResponse<String> response =
          client.send(
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.actualPort() + "/"))
                  .POST(HttpRequest.BodyPublishers.ofString(body))
                  .build(),
              HttpResponse.BodyHandlers.ofString());

      assertThat(response.statusCode()).isEqualTo(200);
      assertThat(seenBody.get(10, TimeUnit.SECONDS)).isEqualTo(body);
      assertThat(seenDecoding.get(10, TimeUnit.SECONDS).decoded().join())
          .extracting(Transaction::getHash)
          .containsExactlyElementsOf(transactions.stream().map(Transaction::getHash).toList());
      assertThat(seenRequest.get(10, TimeUnit.SECONDS)).isEqualTo(new JsonObject(body).getMap());
    } finally {
      vertx.close().toCompletionStage().toCompletableFuture().get();
    }
  }

  @Test
  void readsNothingEarlyForACallerThatIsNotAuthenticated() throws Exception {
    final String body =
        "{\"jsonrpc\":\"2.0\",\"method\":\"engine_newPayloadV4\",\"params\":[{\"transactions\":"
            + encoded(transactions(200))
            + "}],\"id\":1}";
    final Vertx vertx = Vertx.vertx();
    try {
      final Router router = Router.router(vertx);
      router.route().handler(StreamingPayloadReader.handler(10_000_000, request -> false));
      router.route().handler(BodyHandler.create());
      final CompletableFuture<String> seenBody = new CompletableFuture<>();
      final CompletableFuture<Boolean> seenEarly = new CompletableFuture<>();
      router
          .post("/")
          .handler(
              ctx -> {
                seenBody.complete(ctx.body().asString());
                seenEarly.complete(
                    ctx.get(StreamingPayloadReader.EARLY_DECODING) != null
                        || ctx.get(StreamingPayloadReader.PARSED_REQUEST) != null);
                ctx.response().end("{}");
              });
      final HttpServer server =
          vertx
              .createHttpServer()
              .requestHandler(router)
              .listen(0)
              .toCompletionStage()
              .toCompletableFuture()
              .get();
      final HttpResponse<String> response =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(
                          URI.create("http://127.0.0.1:" + server.actualPort() + "/"))
                      .POST(HttpRequest.BodyPublishers.ofString(body))
                      .build(),
                  HttpResponse.BodyHandlers.ofString());

      assertThat(response.statusCode()).isEqualTo(200);
      assertThat(seenBody.get(10, TimeUnit.SECONDS)).isEqualTo(body);
      assertThat(seenEarly.get(10, TimeUnit.SECONDS)).isFalse();
    } finally {
      vertx.close().toCompletionStage().toCompletableFuture().get();
    }
  }

  private Optional<EarlyDecoding> read(final String body, final int chunkSize) throws Exception {
    return feed(body, chunkSize).decoding();
  }

  private Optional<Map<String, Object>> parsed(final String body, final int chunkSize)
      throws Exception {
    return feed(body, chunkSize).request();
  }

  private StreamingPayloadReader feed(final String body, final int chunkSize) throws Exception {
    final StreamingPayloadReader reader = new StreamingPayloadReader();
    final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    for (int from = 0; from < bytes.length; from += chunkSize) {
      final int to = Math.min(bytes.length, from + chunkSize);
      reader.feed(Buffer.buffer().appendBytes(bytes, from, to - from));
    }
    reader.end();
    return reader;
  }

  private List<Transaction> transactions(final int count) {
    return IntStream.range(0, count).mapToObj(i -> gen.transaction()).toList();
  }

  private static List<String> hexes(final List<Transaction> transactions) {
    return transactions.stream()
        .map(t -> TransactionEncoder.encodeOpaqueBytes(t, EncodingContext.BLOCK_BODY).toHexString())
        .toList();
  }

  private static String encoded(final List<Transaction> transactions) {
    return "[\"" + String.join("\",\"", hexes(transactions)) + "\"]";
  }
}
