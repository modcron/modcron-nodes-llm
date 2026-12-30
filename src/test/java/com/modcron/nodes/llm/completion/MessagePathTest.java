// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Message;
import com.modcron.node.NodeError;
import java.lang.reflect.Proxy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.JsonNodeFactory;

/** Which values from a message a file setting takes: a name in its folder, never a way out of it. */
class MessagePathTest {
  /** A message with this value; the variable and the secret "up" are "..", set by the server's operator. */
  static Message message(String value) {
    var payload = JsonNodeFactory.instance.objectNode().put("v", value);
    var variables = JsonNodeFactory.instance.objectNode().put("up", "..");
    return (Message)
        Proxy.newProxyInstance(
            MessagePathTest.class.getClassLoader(),
            new Class<?>[] {Message.class},
            (p, method, a) ->
                switch (method.getName()) {
                  case "payload" -> payload;
                  case "namespaceVariables" -> variables;
                  case "secretValue" -> a[0].equals("up") ? ".." : null;
                  default -> throw new UnsupportedOperationException(method.getName());
                });
  }

  @ParameterizedTest(name = "{0} with {1}")
  @CsvSource({
    "files:out/{{payload.v}}, ../b.csv",
    "files:out/{{payload.v}}/a.csv, ..",
    "files:out/{{payload.v}}, a/../../b.csv",
    "files:out/{{payload.v}}, ..\\b.csv",
    "files:{{payload.v}}, ../b.csv",
    "files:.{{payload.v}}, ./b.csv",
    "' files:{{payload.v}}', ../b.csv",
    "files:{{payload.v}}, ..",
    "{{payload.v}}, files:../b.csv",
    "{{payload.v}}, files:in/../b.csv",
    "/mnt/out/{{payload.v}}, ../b.csv",
    "files:out/.{{payload.v}}/a.csv, .",
    "files:out/{{payload.v}}./a.csv, .",
    "files:out/{{{payload.v}}}, ../b.csv",
    "files:out/{{payload.v}}, '.. '",
    "' {{payload.v}}', ' ../b.csv'",
    "files:out/{{payload.v}}{{payload.v}}, .",
    "files:out/.{{payload.v}}., ''",
  })
  void aValueThatBringsDotsIsRefused(String setting, String value) {
    assertThatThrownBy(() -> MessagePath.files("File", setting, message(value)))
        .isInstanceOf(NodeError.class)
        .hasMessageStartingWith("File is refused: the value of {{")
        .hasMessageContaining("brings a \"..\" into the path");
  }

  @ParameterizedTest(name = "{0} with {1}")
  @CsvSource({
    "files:out/../in/{{payload.v}}, b.csv",
    "files:out/{{payload.v}}/../a.csv, b",
    "files:out/{{payload.v}}, ..b.csv",
    "files:out/{{payload.v}}, b..csv",
    "files:out/{{payload.v}}, ...",
    "files:out/{{payload.v}}, b/c.csv",
    "{{payload.v}}, files:in/b.csv",
    "files:a:{{payload.v}}, ../b.csv",
    "files:out/{{payload.v}}, //host/b.csv",
    "files:out/{{payload.v}}, C:/b.csv",
    "files:out/{{payload.v}}/a.csv, ''",
    "files:out/a{{payload.v}}, ''",
    "files:out/\\{{{{payload.v}}, ''", // a file called {{, typed by the author
    "files:out/a{{payload.v}}, /",
    "files:out/a.png {{payload.v}}, ''",
    "'files: {{payload.v}}', ../b.csv",
    "files:{{payload.v}}, ' ../b.csv'",
    "files:out/{{payload.v}}/, b",
    "files:out/{{vars.up}}/{{payload.v}}, b.csv",
    "files:out/{{secrets.up}}/{{payload.v}}, b.csv",
  })
  void whatTheAuthorOrTheOperatorSetAndPlainNamesAreTaken(String setting, String value) throws Exception {
    assertThat(MessagePath.files("File", setting, message(value))).hasSize(1);
  }

  /** With an empty name, files:out/{{name}} named out itself. */
  @ParameterizedTest(name = "{0} with {1}")
  @CsvSource({
    "files:out/{{payload.v}}, ''",
    "files:out/{{payload.v}}, .",
    "files:out/{{payload.v}}, ./",
    "files:out/{{payload.v}}, ' '",
    "files:out/{{payload.v}}/, ''",
    "files:{{payload.v}}, ''",
    "/mnt/out/{{payload.v}}, ''",
  })
  void aValueThatLeavesTheEndEmptyIsRefused(String setting, String value) {
    assertThatThrownBy(() -> MessagePath.files("File", setting, message(value)))
        .isInstanceOf(NodeError.class)
        .hasMessageStartingWith("File is refused: the value of {{payload.v}} ")
        .hasMessageContaining("leaves the end of the path empty");
  }

  /** A name read from a text file, or a command's output, often ends in a line break. */
  @Test
  void aLineBreakAroundTheWholePathIsLeftOffAndOneInsideItIsRefused() throws Exception {
    for (String end : new String[] {"\n", "\r\n", "\n\n", " \n"})
      assertThat(MessagePath.files("File", "files:in/{{payload.v}}", message("a.png" + end)))
          .containsExactly("files:in/a.png");
    assertThat(MessagePath.files("File", "{{payload.v}}/a.png", message("\nfiles:in"))).containsExactly("files:in/a.png");
    assertThatThrownBy(() -> MessagePath.files("File", "files:in/{{payload.v}}.png", message("a\n")))
        .isInstanceOf(NodeError.class)
        .hasMessageStartingWith("File is refused: the value of {{payload.v}} in the message has a line break in it");
    assertThatThrownBy(() -> MessagePath.files("File", "files:in/{{payload.v}}", message("..\n")))
        .hasMessageContaining("brings a \"..\" into the path");
    assertThatThrownBy(() -> MessagePath.files("File", "files:in/{{payload.v}}", message("\n")))
        .hasMessageContaining("leaves the end of the path empty");
  }

  /** Files is optional: a line that names nothing for this message is no file, however it is made up. */
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"{{payload.v}}", "{{payload.v}}{{payload.v}}", "{{payload.v}} {{payload.v}}"})
  void aLineThatIsEmptyOnceFilledInNamesNoFile(String line) throws Exception {
    assertThat(MessagePath.files("File", line, message(""))).isEmpty();
    assertThat(MessagePath.files("File", line + "\nfiles:in/a.png", message(""))).containsExactly("files:in/a.png");
  }
}
