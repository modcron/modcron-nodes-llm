// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.HeldCaller;
import com.modcron.node.Message;
import com.modcron.node.TriggerHost;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * An Agent hands a tool the very arguments it keeps for the model's next request, not a copy (Node
 * API 0.23: the message handed to a member is the caller's own). So the Agent Tool must send the
 * message on as it came, and change nothing in it, or the model would be told arguments it never
 * gave.
 */
class AgentToolHandsOnTest {

  static final JsonMapper JSON = JsonMapper.builder().build();

  /** A host that keeps what the tool sends on held. */
  @SuppressWarnings("unchecked")
  static TriggerHost<AgentTool.Config> host(AgentTool.Config c, AtomicReference<Message> sent) {
    return (TriggerHost<AgentTool.Config>)
        Proxy.newProxyInstance(
            AgentToolHandsOnTest.class.getClassLoader(),
            new Class<?>[] {TriggerHost.class},
            (proxy, method, args) ->
                switch (method.getName()) {
                  case "config" -> c;
                  case "emitHeld" -> {
                    sent.set((Message) args[1]);
                    yield null;
                  }
                  default ->
                      throw new UnsupportedOperationException("not in this test: " + method);
                });
  }

  /** A message whose payload is the given tree; nothing else of it is read here. */
  static Message message(JsonNode payload) {
    return (Message)
        Proxy.newProxyInstance(
            AgentToolHandsOnTest.class.getClassLoader(),
            new Class<?>[] {Message.class},
            (proxy, method, args) -> {
              if (method.getName().equals("payload")) return payload;
              throw new UnsupportedOperationException("not in this test: " + method);
            });
  }

  static final HeldCaller NOBODY =
      new HeldCaller() {
        @Override
        public Answered answer(Message m) {
          return new Answered(200, 0);
        }

        @Override
        public Answered timedOut() {
          return new Answered(504, 0);
        }

        @Override
        public Answered gone(String why) {
          return new Answered(0, -1);
        }
      };

  @Test
  void aCallsArgumentsGoOnAsTheyCameTheSameTreeWithNothingChanged() throws Exception {
    AgentTool.Config c =
        new AgentTool.Config(
            "get_weather",
            "The weather in a city",
            List.of(
                new AgentTool.Parameter("city", "string", true, "The city"),
                new AgentTool.Parameter("days", "integer", false, null),
                new AgentTool.Parameter("where", "object", false, null)),
            60,
            false);
    ObjectNode arguments =
        (ObjectNode)
            JSON.readTree(
                "{\"city\":\"Hamburg\",\"days\":3,\"where\":{\"lat\":53.55,\"tags\":[\"port\"]}}");
    JsonNode before = arguments.deepCopy();
    Message handed = message(arguments);
    AtomicReference<Message> sent = new AtomicReference<>();

    new AgentTool().call(host(c, sent), handed, Duration.ofSeconds(5), NOBODY);

    assertThat(sent.get().payload()).as("the arguments go on as they came").isSameAs(arguments);
    assertThat(arguments).as("nothing in the arguments is changed").isEqualTo(before);
  }
}
