// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.node.DraftView;
import com.modcron.node.Fact;
import com.modcron.node.Facts;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Overloaded;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Tool Result (design-agent.md §2): the end of an Agent Tool's flow. Answers the call the message
 * carries ({@code NodeHost.answerCall}), the way HTTP Response answers its request, then sends the
 * message on: by {@code answered}, or by {@code nobody-waiting} when no Agent waits for it any
 * more (it gave up, or the message carries no call).
 */
@NodeType(
    id = "tool-result",
    name = "Tool Result",
    category = "llm",
    icon = "tool",
    outputs = {"answered", "nobody-waiting"},
    description =
        "Ends an Agent Tool's flow: what reaches it goes back to the model as the tool's result."
            + " A text value goes as text, anything else as its JSON. Wire error outputs here with"
            + " 'This is an error' set to always, and the model reads the error in words. The"
            + " message then goes on by 'answered', or by 'nobody-waiting' when the Agent no longer"
            + " waits (it gave up, or the message came from no Agent): the tool did run, so that"
            + " is not an error.")
public class ToolResult implements ProcessNode<ToolResult.Config> {

  public record Config(
      @Field(
              label = "Result",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = "What goes back to the model, such as payload or payload.body.")
          String result,
      @Field(
              label = "Send as",
              kind = FieldKind.SELECT,
              options = {"auto", "text", "json"},
              defaultValue = "\"auto\"",
              help = "auto: a text value as text, anything else as its JSON. text: always as text. json: always as JSON.")
          String sendAs,
      @Field(
              label = "This is an error",
              kind = FieldKind.SELECT,
              options = {"never", "always", "when path is true"},
              defaultValue = "\"never\"",
              help =
                  "always: for wiring error outputs here; the model reads the error's words. when path"
                      + " is true: an error when the value at the path below is true.")
          String isError,
      @Field(label = "Error path", kind = FieldKind.PATH, showWhen = "isError=when path is true", help = "Such as payload.failed.")
          String errorPath,
      @Field(
              label = "Largest result (KB)",
              kind = FieldKind.NUMBER,
              defaultValue = "64",
              help = "A longer result is cut, and the model is told so. 1 to 1,024 KB.")
          Integer maxKb) {

    int kb() {
      return maxKb == null ? 64 : maxKb;
    }
  }

  static final JsonNodeFactory F = JsonNodeFactory.instance;

  @Override
  public Facts facts(Config config) {
    return Facts.of(Fact.answersCaller());
  }

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    boolean error = error(c, in);
    long most = c.kb() * 1024L;
    boolean answered;
    // the result's text is made only up to Largest result, never as a copy of a whole large value,
    // and that much is held in working memory until the answer is handed over
    try (MemoryLease room = host.memory().reserve(MemoryEstimate.text(most + 64))) {
      String text = error && in.error() != null ? ResultText.of(in.error().what(), most).told() : text(c, in, most);
      answered = host.answerCall(in.withPayload(F.stringNode(text)), error);
    } catch (Overloaded o) {
      // the waiting Agent is told at once, in a few words (they need no room), rather than at its
      // tool's time limit; the message then goes on by the error output as any refusal does
      String why = "No room in this server's working memory for a result of up to " + c.kb() + " KB now";
      try {
        host.answerCall(in.withPayload(F.stringNode(why + "; the tool was carried out, its result is lost."
            + " Ask for less, or try again later.")), true);
      } catch (UnsupportedOperationException old) {
        throw new NodeError(ToolCalls.NEEDS_010);
      }
      throw new NodeError(why + ": " + o.getMessage(), o);
    } catch (UnsupportedOperationException old) {
      throw new NodeError(ToolCalls.NEEDS_010);
    }
    if (!answered) {
      host.log().info("Nobody waits for this result any more (the Agent gave up, or the message came from no Agent)");
      return Outputs.to("nobody-waiting", in);
    }
    return Outputs.to("answered", in);
  }

  private static boolean error(Config c, Message in) throws NodeError {
    return switch (c.isError() == null ? "never" : c.isError()) {
      case "never" -> false;
      case "always" -> true;
      case "when path is true" -> {
        if (c.errorPath() == null || c.errorPath().isBlank()) {
          throw new NodeError("Set the error path, or choose never or always");
        }
        yield read(c.errorPath(), in).asBoolean(false);
      }
      default -> throw new NodeError("'This is an error' is never, always or when path is true");
    };
  }

  private static String text(Config c, Message in, long most) throws NodeError {
    JsonNode v = read(c.result() == null || c.result().isBlank() ? "payload" : c.result(), in);
    String as = c.sendAs() == null ? "auto" : c.sendAs();
    if (v == null || v.isMissingNode()) {
      return "";
    }
    return switch (as) {
      case "text" -> v.isValueNode() && !v.isNull()
          ? ResultText.of(v.asString(), most).told()
          : ResultText.of(v, true, most).told();
      case "json" -> ResultText.of(v, true, most).told();
      default -> ResultText.of(v, false, most).told();
    };
  }

  private static JsonNode read(String path, Message in) throws NodeError {
    try {
      JsonNode v = Path.parse(path.strip()).read(in);
      return v == null ? F.missingNode() : v;
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad path " + path + ": " + e.getMessage(), e);
    }
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> p = new ArrayList<>();
    if (c.kb() < 1 || c.kb() > 1024) {
      p.add(Problem.error("maxKb", "The largest result is 1 to 1,024 KB."));
    }
    if (c.result() != null && !c.result().isBlank() && !Path.isValid(c.result().strip())) {
      p.add(Problem.error("result", "The result is a path such as payload or payload.body."));
    }
    if ("when path is true".equals(c.isError()) && (c.errorPath() == null || !Path.isValid(c.errorPath().strip()))) {
      p.add(Problem.error("errorPath", "Set the error path, such as payload.failed."));
    }
    return p;
  }
}
