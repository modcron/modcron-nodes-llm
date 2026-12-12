// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.node.DraftView;
import com.modcron.node.Fact;
import com.modcron.node.Facts;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.HeldCaller;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeType;
import com.modcron.node.Problem;
import com.modcron.node.Served;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.node.Triggerable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * An Agent Tool (design-agent.md §2): the start of a tool's flow. An Agent that picked it hands it
 * a whole message per call ({@code Member.call}), its payload the model's arguments, checked here
 * against the parameters; the flow's Tool Result answers the call.
 */
@NodeType(
    id = "agent-tool",
    name = "Agent Tool",
    category = "triggers",
    icon = "tool",
    replyConnector = true,
    description =
        "One tool an Agent may call. Each call is one message: the Agent's message, with the model's"
            + " arguments as the payload, in the same trace. End the tool's flow with a Tool Result:"
            + " what reaches it goes back to the model (what reaches this node's reply connector"
            + " does too). The arguments are checked against the"
            + " parameters before the flow sees them. With no result within the time limit the"
            + " model is told so; the call is never made twice.")
public class AgentTool implements TriggerNode<AgentTool.Config>, Triggerable<AgentTool.Config>, Served<AgentTool.Config> {

  /** One parameter of the tool. */
  public record Parameter(
      @Field(label = "Name", required = true, help = "The argument's name, such as city.") String name,
      @Field(
              label = "Type",
              kind = FieldKind.SELECT,
              options = {"string", "number", "integer", "boolean", "object", "array"},
              defaultValue = "\"string\"",
              help = "The JSON type the argument must have.")
          String type,
      @Field(
              label = "Required",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help = "A call without this argument is refused.")
          Boolean required,
      @Field(label = "Description", help = "What the model should give here, such as 'The city, in English'.")
          String description) {}

  public record Config(
      @Field(
              label = "Tool name",
              required = true,
              help =
                  "What the model calls it, such as get_weather: a letter or '_' first, then letters,"
                      + " digits, '_' or '-', 64 at most (the rule every provider takes).")
          String name,
      @Field(
              label = "Description",
              kind = FieldKind.MULTILINE,
              help = "What the tool does and when to use it: the model decides from this whether to call it.")
          String description,
      @Field(
              label = "Parameters",
              kind = FieldKind.ROWS,
              help =
                  "The arguments the tool takes. A call that does not fit is answered to the model in"
                      + " words; the flow does not see it.")
          List<Parameter> parameters,
      @Field(
              label = "Time limit (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "60",
              help =
                  "How long the Agent waits for this tool's result, 1 to 3,600 seconds. After that"
                      + " the model is told the tool gave no result in time.")
          Integer timeLimitSeconds,
      @Field(
              label = "Also from other namespaces",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help = "Ticked, Agents in other namespaces can pick this tool too, as a Link In is opened.")
          Boolean fromOtherNamespaces) {

    String nameStripped() {
      return name == null ? "" : name.strip();
    }

    List<Parameter> params() {
      return parameters == null ? List.of() : parameters;
    }

    Duration time() {
      return Duration.ofSeconds(timeLimitSeconds == null ? 60 : timeLimitSeconds);
    }

    /** The JSON Schema the model is given, and calls are checked against. */
    ObjectNode schema() {
      List<ToolArgs.Param> ps = new ArrayList<>();
      for (Parameter p : params()) {
        if (p != null && p.name() != null && !p.name().isBlank()) {
          ps.add(new ToolArgs.Param(
              p.name().strip(), p.type() == null || p.type().isBlank() ? "string" : p.type().strip(),
              Boolean.TRUE.equals(p.required()), p.description()));
        }
      }
      return ToolArgs.schema(ps);
    }
  }

  static final JsonNodeFactory F = JsonNodeFactory.instance;

  static final int MAX_SECONDS = 3600;

  @Override
  public void start(TriggerHost<Config> host) {
    // calls come from Agents (Member.call); the node holds no listener
  }

  @Override
  public Facts facts(Config config) {
    return Facts.of(Fact.holdsCaller());
  }

  /** What an Agent sees of this tool: its name, description, schema and time limit. */
  @Override
  public JsonNode shown(Config c) {
    ObjectNode o = F.objectNode().put("name", c.nameStripped());
    o.put("description", c.description() == null ? "" : c.description().strip());
    o.set("schema", c.schema());
    o.put("timeLimitSeconds", c.time().toSeconds());
    return o;
  }

  /** One call from an Agent: the arguments are checked, then the message goes on held. */
  @Override
  public void call(TriggerHost<Config> host, Message message, Duration deadline, HeldCaller caller)
      throws Exception {
    Config c = host.config();
    if (!message.payload().isObject()) {
      throw new NodeError("Not called: the arguments are not an object");
    }
    List<String> wrong = ToolArgs.check(c.schema(), (ObjectNode) message.payload());
    if (!wrong.isEmpty()) {
      throw new NodeError("Not called: " + String.join(" ", wrong));
    }
    host.emitHeld("out", message, deadline, caller);
  }

  /** By hand: one call with the arguments typed in; the node log says what the model would get. */
  @Override
  public void trigger(TriggerHost<Config> host, JsonNode payload) throws Exception {
    Config c = host.config();
    JsonNode args = payload == null || payload.isNull() ? F.objectNode() : payload;
    if (!args.isObject()) {
      throw new NodeError("The arguments are an object, such as {\"city\": \"Hamburg\"}");
    }
    List<String> wrong = ToolArgs.check(c.schema(), (ObjectNode) args);
    if (!wrong.isEmpty()) {
      throw new NodeError("A model's call with these arguments would be refused: " + String.join(" ", wrong));
    }
    host.emitHeld("out", host.newMessage(args), c.time(), new LogCaller(host, c));
  }

  /** The caller of a call by hand: says in the node log what the model would have been sent. */
  private record LogCaller(TriggerHost<Config> host, Config c) implements HeldCaller {
    @Override
    public Answered answer(Message reply) {
      ToolCalls.Answer a = ToolCalls.answer(reply);
      host.log().info("The model would get" + (a.error() ? " (an error): " : ": ") + a.text());
      return new Answered(200, a.text().length());
    }

    @Override
    public Answered timedOut() {
      host.log().info("The model would get: " + ToolCalls.noResultWords(c.nameStripped(), c.time()));
      return new Answered(504, 0);
    }

    @Override
    public Answered gone(String why) {
      return new Answered(0, -1);
    }
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> p = new ArrayList<>();
    String name = c.nameStripped();
    if (name.isEmpty()) {
      p.add(Problem.error("name", "A tool name is required."));
    } else if (!ToolArgs.TOOL_NAME.matcher(name).matches()) {
      p.add(Problem.error("name", "A tool name starts with a letter or '_', then letters, digits, '_' or '-', 64 at most"
          + " (no spaces), such as get_weather: the rule every provider takes (Gemini takes no digit or '-' first)."));
    } else {
      for (JsonNode other : draft.otherConfigs("agent-tool")) {
        if (name.equals(other.path("name").asString("").strip())) {
          p.add(Problem.error("name", "Another Agent Tool in this namespace is called '" + name + "': tool names are unique."));
          break;
        }
      }
    }
    if (c.description() == null || c.description().isBlank()) {
      p.add(Problem.warning("description", "No description: the model decides from it whether and how to call the tool."));
    }
    Set<String> seen = new HashSet<>();
    for (Parameter param : c.params()) {
      String n = param == null || param.name() == null ? "" : param.name().strip();
      if (n.isEmpty()) {
        p.add(Problem.error("parameters", "Every parameter needs a name."));
      } else if (!ToolArgs.PARAM_NAME.matcher(n).matches()) {
        p.add(Problem.error("parameters", "The parameter name '" + n + "' is not usable: start with a letter or '_',"
            + " then letters, digits or '_', at most 64."));
      } else if (!seen.add(n)) {
        p.add(Problem.error("parameters", "Two parameters are called '" + n + "'."));
      }
      if (param != null && param.type() != null && !param.type().isBlank()
          && !ToolArgs.TYPES.contains(param.type().strip())) {
        p.add(Problem.error("parameters", "The parameter '" + n + "' has the type '" + param.type()
            + "'; choose one of " + String.join(", ", ToolArgs.TYPES) + "."));
      }
    }
    if (c.timeLimitSeconds() != null && (c.timeLimitSeconds() < 1 || c.timeLimitSeconds() > MAX_SECONDS)) {
      p.add(Problem.error("timeLimitSeconds", "The time limit is 1 to 3,600 seconds."));
    }
    return p;
  }
}
