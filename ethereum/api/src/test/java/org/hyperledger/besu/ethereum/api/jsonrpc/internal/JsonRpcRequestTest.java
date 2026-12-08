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
package org.hyperledger.besu.ethereum.api.jsonrpc.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.vertx.core.json.JsonObject;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JsonRpcRequestTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"jsonrpc\":\"2.0\",\"method\":\"engine_newPayloadV4\",\"params\":[{\"a\":[\"0x1\",{\"b\":null}]},[],\"0x2\"],\"id\":1}",
        "{\"jsonrpc\":\"2.0\",\"method\":\"m\",\"params\":[],\"id\":12345678901}",
        "{\"jsonrpc\":\"2.0\",\"method\":\"m\",\"params\":[1,-2,true,null],\"id\":\"abc\"}",
        "{\"method\":\"m\",\"id\":123456789012345678901234567890}",
        "{\"method\":\"m\",\"params\":null,\"id\":null}",
        "{\"method\":\"m\",\"params\":[\"x\"]}",
        "{\"method\":\"m\",\"params\":[[[]],{}],\"id\":7,\"extra\":{\"c\":1}}"
      })
  void buildsATreeAsMappingDoes(final String body) {
    final JsonObject tree = new JsonObject(body);

    final JsonRpcRequest mapped = tree.mapTo(JsonRpcRequest.class);

    assertThat(JsonRpcRequest.fromTree(tree.getMap())).contains(mapped);
    assertThat(JsonRpcRequest.fromTree(tree.getMap()).get().isNotification())
        .isEqualTo(mapped.isNotification());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"jsonrpc\":2,\"method\":\"m\",\"params\":[],\"id\":1}",
        "{\"method\":7,\"params\":[],\"id\":1}",
        "{\"params\":[],\"id\":1}",
        "{\"method\":\"m\",\"params\":{\"a\":1},\"id\":1}",
        "{\"method\":\"m\",\"params\":[],\"id\":true}",
        "{\"method\":\"m\",\"params\":[],\"id\":[1]}"
      })
  void leavesATreeThatNeedsConvertingToMapping(final String body) {
    assertThat(JsonRpcRequest.fromTree(new JsonObject(body).getMap())).isEmpty();
  }
}
