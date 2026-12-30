// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.nodes.llm.provider.LlmProvider;
import com.modcron.testing.NodeHarness;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

/** Which files the Files setting names: a value from the message chooses names in it, not other places or more files. */
class FilesTest {
  static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0, 0, 1};

  @TempDir Path area;
  FakeService fake;

  @BeforeEach
  void up() throws Exception {
    fake = FakeService.start();
    fake.on("POST", "/v1/chat/completions", s -> Answer.json(LlmCompletionTest.recorded("openai/chat.json")));
    Files.createDirectories(area.resolve("in"));
    for (String name : new String[] {"in/a.png", "in/b.png", "secret.png"}) Files.write(area.resolve(name), PNG);
  }

  @AfterEach
  void down() {
    fake.close();
  }

  NodeHarness node(String files) {
    return NodeHarness.of(LlmCompletion.class)
        .config(Map.of("provider", "llm", "model", "m-1", "userPrompt", "Hi", "files", files))
        .service("llm", new LlmProvider("custom", "openai", fake.base() + "/v1", "k", null, null, null, null, null))
        .fileArea("files", area)
        .variable("up", "..")
        .start();
  }

  static String payload(String value) {
    return JsonNodeFactory.instance.objectNode().put("f", value.replace("|", "\n")).toString();
  }

  /** The images of the call sent. */
  int images() {
    int n = 0;
    for (var part : JsonMapper.shared().readTree(fake.seen().getLast().text()).path("messages").get(0).path("content"))
      if (part.path("type").asString("").equals("image_url")) n++;
    return n;
  }

  /** | stands for a line break. A value could bring .. into the path, and a line break in it added a file. */
  @ParameterizedTest(name = "{0} with {1}")
  @CsvSource({
    "files:in/{{payload.f}}, ../secret.png, brings a \"..\" into the path",
    "{{payload.f}}, files:in/a.png|files:in/../secret.png, brings a \"..\" into the path",
    "files:in/{{payload.f}}, a.png|files:secret.png, has a line break in it",
    "files:in/{{payload.f}}, '', leaves the end of the path empty",
    "files:in/{{payload.f}}, ., leaves the end of the path empty",
  })
  void aValueThatLeadsElsewhereIsRefusedBeforeAnyCall(String files, String value, String words) {
    try (NodeHarness h = node(files)) {
      h.send(payload(value));
      assertThat(h.nextError().error().what())
          .startsWith("Files is refused: the value of {{payload.f}} in the message ")
          .contains(words);
    }
    assertThat(fake.seen()).isEmpty();
  }

  @ParameterizedTest(name = "{0} with {1}")
  @CsvSource({
    "files:in/{{payload.f}}, a.png, 1",
    "{{payload.f}}, files:in/a.png|files:in/b.png, 2",
    "{{payload.f}}, files:in/a.png||  files:in/b.png  |, 2",
    "files:in/a.png|files:in/{{payload.f}}, b.png, 2",
    "files:in/../{{payload.f}}, secret.png, 1",
    "files:in/{{vars.up}}/{{payload.f}}, secret.png, 1",
  })
  void theFilesNamedAreSent(String files, String value, int images) {
    try (NodeHarness h = node(files.replace("|", "\n"))) {
      h.send(payload(value));
      h.next("out");
    }
    assertThat(images()).isEqualTo(images);
  }

  /** Files is optional: a message that names none is sent without one. */
  @Test
  void aPlaceholderThatGivesNothingSendsNoFile() {
    try (NodeHarness h = node("{{payload.f}}")) {
      h.send("{}");
      h.next("out");
    }
    assertThat(fake.seen()).hasSize(1);
  }
}
