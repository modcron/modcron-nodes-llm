// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * A tool's arguments: the JSON Schema the model is given, made from the tool's parameter list, and
 * the check of a call's arguments against it, in words the model can act on.
 */
final class ToolArgs {
  private static final JsonNodeFactory F = JsonNodeFactory.instance;

  /** A tool name every API style takes: 1 to 64 letters, digits, '_' or '-'. */
  static final Pattern TOOL_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]{0,63}");

  /** A parameter name every API style takes. */
  static final Pattern PARAM_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");

  static final List<String> TYPES = List.of("string", "number", "integer", "boolean", "object", "array");

  /** One parameter of a tool. */
  record Param(String name, String type, boolean required, String description) {}

  private ToolArgs() {}

  /** The JSON Schema for a parameter list: an object of those properties, nothing else. */
  static ObjectNode schema(List<Param> params) {
    ObjectNode s = F.objectNode().put("type", "object");
    ObjectNode props = s.putObject("properties");
    ArrayNode required = F.arrayNode();
    for (Param p : params) {
      ObjectNode o = props.putObject(p.name()).put("type", p.type() == null ? "string" : p.type());
      if (p.description() != null && !p.description().isBlank()) {
        o.put("description", p.description());
      }
      if ("array".equals(p.type())) {
        o.putObject("items");
      }
      if (p.required()) {
        required.add(p.name());
      }
    }
    if (!required.isEmpty()) {
      s.set("required", required);
    }
    s.put("additionalProperties", false);
    return s;
  }

  /** What is wrong with these arguments for this schema, one sentence each; empty when they fit. */
  static List<String> check(ObjectNode schema, ObjectNode args) {
    List<String> wrong = new ArrayList<>();
    JsonNode props = schema.path("properties");
    for (JsonNode r : schema.path("required")) {
      String name = r.asString("");
      if (!args.has(name) || args.get(name).isNull()) {
        wrong.add("The argument '" + name + "' is required.");
      }
    }
    for (Map.Entry<String, JsonNode> e : args.properties()) {
      JsonNode p = props.get(e.getKey());
      if (p == null) {
        if (schema.path("additionalProperties").asBoolean(true) == false) {
          wrong.add("There is no argument '" + e.getKey() + "'.");
        }
        continue;
      }
      String type = p.path("type").asString("");
      if (!e.getValue().isNull() && !fits(type, e.getValue())) {
        wrong.add("The argument '" + e.getKey() + "' must be " + article(type) + ".");
      }
    }
    return wrong;
  }

  private static boolean fits(String type, JsonNode v) {
    return switch (type) {
      case "string" -> v.isString();
      case "number" -> v.isNumber();
      case "integer" -> v.isIntegralNumber() || (v.isNumber() && v.asDouble() == Math.rint(v.asDouble()));
      case "boolean" -> v.isBoolean();
      case "object" -> v.isObject();
      case "array" -> v.isArray();
      default -> true;
    };
  }

  private static String article(String type) {
    return switch (type) {
      case "integer", "array", "object" -> "an " + type;
      case "string" -> "a text";
      case "boolean" -> "true or false";
      default -> "a " + type;
    };
  }
}
