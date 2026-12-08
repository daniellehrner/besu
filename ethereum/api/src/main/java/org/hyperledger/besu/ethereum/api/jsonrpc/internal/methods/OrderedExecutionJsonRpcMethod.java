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
package org.hyperledger.besu.ethereum.api.jsonrpc.internal.methods;

import static com.google.common.base.Preconditions.checkState;

import org.hyperledger.besu.datatypes.HardforkId;
import org.hyperledger.besu.ethereum.api.jsonrpc.internal.JsonRpcRequest;
import org.hyperledger.besu.ethereum.api.jsonrpc.internal.JsonRpcRequestContext;
import org.hyperledger.besu.ethereum.api.jsonrpc.internal.response.JsonRpcErrorResponse;
import org.hyperledger.besu.ethereum.api.jsonrpc.internal.response.JsonRpcResponse;
import org.hyperledger.besu.ethereum.api.jsonrpc.internal.response.RpcErrorType;
import org.hyperledger.besu.ethereum.core.json.TransactionJson.BlockBodyListDeserializer;
import org.hyperledger.besu.ethereum.core.json.TransactionJson.BlockBodyListDeserializer.EarlyDecoding;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import com.google.common.base.Suppliers;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;

/**
 * Base class for the engine methods whose calls are processed serially, in the order they were
 * received: the {@code engine_forkchoiceUpdated} and {@code engine_newPayload} series (see the
 * respective V1 classes).
 *
 * <p>Each series runs on a single thread of its own, created from the engine consensus API's
 * existing Vertx instance (the same one backing {@code EngineQosTimer}), so calls are serialized
 * globally in arrival order regardless of which HTTP connection they arrive on. A call also waits
 * for the calls of the other series received before it, except a forkchoiceUpdated call that no
 * longer depends on them (see {@link #dependsOnEarlierCalls}).
 */
public abstract class OrderedExecutionJsonRpcMethod extends ExecutionEngineJsonRpcMethod {

  /**
   * The method series a call belongs to, which decides the calls it runs in order with and the
   * calls of the other series it waits for.
   */
  protected enum EngineOrderPrecedence {
    /** The {@code engine_forkchoiceUpdated} calls. */
    FORKCHOICE_UPDATED,
    /** The {@code engine_newPayload} calls. */
    NEW_PAYLOAD
  }

  // Must be <= the engine HTTP timeout so Thread A is released before the HTTP timer writes a
  // response. Uses the same default (30s) as JsonRpcConfiguration.DEFAULT_HTTP_TIMEOUT_SEC.
  private static final long ENGINE_API_RESPONSE_TIMEOUT_MS = 30_000L;

  // set while a request is handled whole on the thread of its series
  private static final ThreadLocal<Boolean> ON_SEQUENCER_THREAD =
      ThreadLocal.withInitial(() -> false);

  private final EngineOrderPrecedence precedence;
  private final EngineCallSequencer sequencer;

  protected OrderedExecutionJsonRpcMethod(
      final ConstructorArguments constructorArguments,
      final HardforkId minSupportedFork,
      final HardforkId firstUnsupportedFork,
      final EngineOrderPrecedence precedence) {
    super(constructorArguments, minSupportedFork, firstUnsupportedFork);
    this.precedence = precedence;
    this.sequencer = EngineCallSequencer.of(syncVertx);
  }

  /**
   * Handles a whole request on the thread its series runs on, in the order of the calls handed over
   * so far, so that the call is answered there instead of on a worker thread waiting for it.
   *
   * @param request the parsed request, which a forkchoiceUpdated call is asked about whether it
   *     still depends on the earlier calls
   * @param handler the handler of the request, which calls {@link #response} on that thread
   * @return completes once the request is handled
   */
  public final Future<Void> handleOnSequencerThread(
      final JsonObject request, final Runnable handler) {
    final Supplier<Void> whole =
        () -> {
          ON_SEQUENCER_THREAD.set(true);
          try {
            handler.run();
          } finally {
            ON_SEQUENCER_THREAD.set(false);
          }
          return null;
        };
    return switch (precedence) {
      case FORKCHOICE_UPDATED -> {
        final Supplier<Optional<JsonRpcRequestContext>> context =
            Suppliers.memoize(() -> requestContext(request));
        yield sequencer.forkchoiceUpdated(
            // a request that cannot be read waits, and its call reports it
            () -> context.get().map(this::dependsOnEarlierCalls).orElse(true), whole);
      }
      case NEW_PAYLOAD -> sequencer.newPayload(whole);
    };
  }

  private static Optional<JsonRpcRequestContext> requestContext(final JsonObject request) {
    try {
      return Optional.of(new JsonRpcRequestContext(request.mapTo(JsonRpcRequest.class)));
    } catch (final RuntimeException e) {
      return Optional.empty();
    }
  }

  @Override
  public final JsonRpcResponse response(final JsonRpcRequestContext request) {
    if (ON_SEQUENCER_THREAD.get()) {
      return computeResponseSafely(request);
    }
    final CompletableFuture<JsonRpcResponse> cf = new CompletableFuture<>();
    // the parameters are read on the thread of the series, with what was decoded on this one
    final EarlyDecoding earlyDecoding = BlockBodyListDeserializer.currentEarlyDecoding();
    final Supplier<JsonRpcResponse> call =
        () ->
            BlockBodyListDeserializer.withEarlyDecoding(
                earlyDecoding, () -> computeResponseSafely(request));
    final Future<JsonRpcResponse> response =
        switch (precedence) {
          case FORKCHOICE_UPDATED ->
              sequencer.forkchoiceUpdated(() -> dependsOnEarlierCalls(request), call);
          case NEW_PAYLOAD -> sequencer.newPayload(call);
        };
    response.onComplete(
        result -> {
          // computeResponseSafely never throws, so a failure here means the executor could not run
          // the task at all (e.g. rejected because it is closing during shutdown); complete
          // exceptionally so the ExecutionException branch below returns INTERNAL_ERROR instead of
          // a null response
          if (result.succeeded()) {
            cf.complete(result.result());
          } else {
            cf.completeExceptionally(result.cause());
          }
        });

    try {
      return cf.get(ENGINE_API_RESPONSE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    } catch (final TimeoutException e) {
      logger()
          .debug(
              "Timeout waiting for engine API response for {}, releasing worker thread",
              this.getName());
      return new JsonRpcErrorResponse(request.getRequest().getId(), RpcErrorType.TIMEOUT_ERROR);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      logger().error("Failed to get execution engine response", e);
      return new JsonRpcErrorResponse(request.getRequest().getId(), RpcErrorType.TIMEOUT_ERROR);
    } catch (final ExecutionException e) {
      logger().error("Failed to get execution engine response", e);
      return new JsonRpcErrorResponse(request.getRequest().getId(), RpcErrorType.INTERNAL_ERROR);
    }
  }

  /**
   * Returns whether a call still depends on the calls of the other series received before it, and
   * so waits for them. Only forkchoiceUpdated calls are asked, as a newPayload call always waits
   * for the forkchoiceUpdated calls received before it. Asked on the forkchoiceUpdated thread once
   * the forkchoiceUpdated calls received before it have finished, and again each time one of the
   * newPayload calls received before it finishes.
   *
   * @param request the request
   * @return whether the call still waits for the calls of the other series received before it
   */
  protected boolean dependsOnEarlierCalls(final JsonRpcRequestContext request) {
    return true;
  }

  /**
   * Queues work to run once this newPayload call has replied, before the next newPayload call and
   * before any forkchoiceUpdated call that waits for this one. No forkchoiceUpdated call runs at
   * the same time as the work. Called while the call runs.
   *
   * @param work the work to run
   */
  protected final void queueAfterReply(final Runnable work) {
    checkState(
        precedence == EngineOrderPrecedence.NEW_PAYLOAD,
        "Only newPayload calls queue work after their reply");
    sequencer.queueAfterReply(work);
  }
}
