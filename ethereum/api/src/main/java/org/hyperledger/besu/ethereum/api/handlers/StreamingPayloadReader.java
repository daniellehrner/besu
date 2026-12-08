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

import org.hyperledger.besu.ethereum.core.json.TransactionJson.BlockBodyListDeserializer.EarlyDecoding;
import org.hyperledger.besu.ethereum.core.json.TransactionJson.BlockBodyListDeserializer.StreamingDecoding;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.async.ByteArrayFeeder;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.vertx.core.Handler;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.jackson.DatabindCodec;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.impl.RoutingContextInternal;

/**
 * Reads the body of a large request as it arrives, and starts decoding the transactions of a new
 * payload as soon as each has arrived, before the rest of the body has. The request is parsed as it
 * arrives too, into what Vert.x would parse it into, so that it is ready when its last byte is.
 */
public final class StreamingPayloadReader {

  /** The key of the request, parsed as it arrived, in the routing context. */
  public static final String PARSED_REQUEST = "streamParsedRequest";

  /** The key of the decoding of a new payload's transactions in the routing context. */
  public static final String EARLY_DECODING = "streamEarlyDecoding";

  private static final long MIN_BODY_BYTES = 32 * 1024;
  private static final int MAX_DEPTH = 64;

  private final JsonParser parser;
  private final ByteArrayFeeder feeder;
  private int depth;
  private String field;
  private int fieldDepth;
  private boolean isNewPayload;
  private boolean inParams;
  private int paramsSeen;
  private boolean inPayload;
  private StreamingDecoding transactions;
  private EarlyDecoding decoding;
  private boolean done;
  // the request as it is parsed: the containers it is in, and the field each is to be put under
  private final Object[] containers = new Object[MAX_DEPTH + 1];
  private final String[] fields = new String[MAX_DEPTH + 1];
  private Map<String, Object> request;
  private boolean building = true;
  private boolean isFirstValue = true;

  StreamingPayloadReader() throws IOException {
    // the factory Vert.x parses requests with, for the same limits and features
    parser = DatabindCodec.mapper().getFactory().createNonBlockingByteArrayParser();
    feeder = (ByteArrayFeeder) parser.getNonBlockingInputFeeder();
  }

  /**
   * A handler that reads a large request body as it arrives, in place of the body handler that
   * follows it, which then lets the request through.
   *
   * @param bodyLimit the largest body accepted, or -1
   * @param authenticated whether a request is authenticated, known before any of its body is read
   * @return the handler
   */
  public static Handler<RoutingContext> handler(
      final long bodyLimit, final Predicate<HttpServerRequest> authenticated) {
    return ctx -> {
      final HttpServerRequest request = ctx.request();
      final long contentLength = contentLength(request);
      if (!HttpMethod.POST.equals(request.method())
          || contentLength < MIN_BODY_BYTES
          || (bodyLimit != -1 && contentLength > bodyLimit)
          || request.getHeader(HttpHeaderNames.EXPECT) != null
          || request.isEnded()
          || ((RoutingContextInternal) ctx).seenHandler(RoutingContextInternal.BODY_HANDLER)) {
        ctx.next();
        return;
      }
      // no work is done ahead for a caller that is not authenticated
      if (!authenticated.test(request)) {
        ctx.next();
        return;
      }
      final StreamingPayloadReader reader;
      try {
        reader = new StreamingPayloadReader();
      } catch (final IOException e) {
        ctx.next();
        return;
      }
      ((RoutingContextInternal) ctx).visitHandler(RoutingContextInternal.BODY_HANDLER);
      final Buffer body = Buffer.buffer((int) contentLength);
      request
          .handler(
              chunk -> {
                if (ctx.failed()) {
                  return;
                }
                if (body.length() + chunk.length() > contentLength) {
                  ctx.fail(400);
                  return;
                }
                body.appendBuffer(chunk);
                reader.feed(chunk);
              })
          .exceptionHandler(ctx::fail)
          .endHandler(
              ignored -> {
                if (ctx.failed()) {
                  return;
                }
                ((RoutingContextInternal) ctx).setBody(body);
                reader.end();
                reader.decoding().ifPresent(decoding -> ctx.put(EARLY_DECODING, decoding));
                reader.request().ifPresent(parsed -> ctx.put(PARSED_REQUEST, parsed));
                ctx.next();
              })
          .resume();
    };
  }

  private static long contentLength(final HttpServerRequest request) {
    final String header = request.getHeader(HttpHeaderNames.CONTENT_LENGTH);
    if (header == null) {
      return -1;
    }
    try {
      return Long.parseLong(header);
    } catch (final NumberFormatException e) {
      return -1;
    }
  }

  Optional<EarlyDecoding> decoding() {
    return Optional.ofNullable(decoding);
  }

  Optional<Map<String, Object>> request() {
    return Optional.ofNullable(request);
  }

  /** Ends the body: the request only counts if nothing but white space follows it. */
  void end() {
    if (done) {
      return;
    }
    try {
      feeder.endOfInput();
      if (parser.nextToken() != null) {
        abandonRequest();
      }
    } catch (final IOException | RuntimeException e) {
      abandonRequest();
    }
    done = true;
  }

  void feed(final Buffer chunk) {
    if (done) {
      return;
    }
    try {
      final byte[] bytes = chunk.getBytes();
      feeder.feedInput(bytes, 0, bytes.length);
      JsonToken token;
      while (!done && (token = parser.nextToken()) != null && token != JsonToken.NOT_AVAILABLE) {
        read(token);
      }
    } catch (final IOException | RuntimeException e) {
      // the request is parsed whole later on, which reports what is wrong with it
      stop();
    }
  }

  private void read(final JsonToken token) throws IOException {
    if (depth == 0 && !isFirstValue) {
      // something follows the request
      abandonRequest();
      return;
    }
    switch (token) {
      case FIELD_NAME -> {
        field = parser.currentName();
        fieldDepth = depth;
        if (building && ((Map<?, ?>) containers[depth]).containsKey(field)) {
          // which of the two counts is left to the whole parse
          abandonRequest();
        } else if (building) {
          fields[depth] = field;
        }
      }
      case START_OBJECT, START_ARRAY -> {
        if (transactions != null && depth == 4) {
          // not a transaction, left to the parameters' reading to reject
          stop();
          return;
        }
        if (depth == 2 && inParams) {
          paramsSeen++;
        }
        if ((depth == 0 && token != JsonToken.START_OBJECT) || depth == MAX_DEPTH) {
          abandonRequest();
        }
        depth++;
        if (building) {
          containers[depth] =
              token == JsonToken.START_OBJECT
                  ? new LinkedHashMap<String, Object>()
                  : new ArrayList<Object>();
        }
        if (token == JsonToken.START_ARRAY && depth == 2 && fieldDepth == 1) {
          inParams = "params".equals(field);
          if (inParams && !isNewPayload) {
            // the method has to come first, to know the parameters are those of a new payload
            stop();
          }
        } else if (token == JsonToken.START_OBJECT && depth == 3 && inParams && paramsSeen == 1) {
          inPayload = true;
        } else if (token == JsonToken.START_ARRAY
            && depth == 4
            && inPayload
            && fieldDepth == 3
            && "transactions".equals(field)) {
          transactions = new StreamingDecoding();
        }
      }
      case END_OBJECT, END_ARRAY -> {
        if (transactions != null && depth == 4) {
          decoding = transactions.finish();
          transactions = null;
        }
        final Object container = building ? containers[depth] : null;
        if (building) {
          containers[depth] = null;
        }
        depth--;
        if (depth == 0) {
          isFirstValue = false;
        }
        add(container);
      }
      case VALUE_STRING -> {
        final String text = parser.getText();
        if (transactions != null && depth == 4) {
          transactions.add(text);
        } else if (depth == 1 && "method".equals(field)) {
          isNewPayload = text.startsWith("engine_newPayload");
          if (!isNewPayload) {
            stop();
            return;
          }
        } else if (depth == 2 && inParams) {
          paramsSeen++;
        }
        add(text);
      }
      default -> {
        if (transactions != null && depth == 4) {
          // not a transaction, left to the parameters' reading to reject
          stop();
          return;
        }
        if (depth == 2 && inParams) {
          paramsSeen++;
        }
        switch (token) {
          case VALUE_NUMBER_INT -> add(parser.getNumberValue());
          case VALUE_TRUE -> add(Boolean.TRUE);
          case VALUE_FALSE -> add(Boolean.FALSE);
          case VALUE_NULL -> add(null);
          // a fraction is left to the whole parse, which reads it as Vert.x is configured to
          default -> abandonRequest();
        }
      }
    }
  }

  @SuppressWarnings("unchecked")
  private void add(final Object value) {
    if (!building) {
      return;
    }
    if (depth == 0) {
      if (value instanceof Map<?, ?> map) {
        request = (Map<String, Object>) map;
      } else {
        abandonRequest();
      }
    } else if (containers[depth] instanceof Map<?, ?> map) {
      ((Map<String, Object>) map).put(fields[depth], value);
    } else {
      ((List<Object>) containers[depth]).add(value);
    }
  }

  private void abandonRequest() {
    building = false;
    request = null;
    Arrays.fill(containers, null);
  }

  private void stop() {
    done = true;
    transactions = null;
    decoding = null;
    abandonRequest();
  }
}
