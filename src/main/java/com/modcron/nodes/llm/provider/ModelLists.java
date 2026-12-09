// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import com.modcron.kit.KitAnswer;
import com.modcron.node.Choice;
import com.modcron.node.FormView;
import com.modcron.node.NodeError;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import tools.jackson.databind.JsonNode;

/**
 * Live choices for configuration forms: the models a provider offers, and a page walker for any
 * other list (voices). A node type calls these from its {@code options(source, config, form)}. A
 * list that cannot be had is a {@link NodeError} in words, so the form takes free text and shows
 * why.
 */
public final class ModelLists {
  /** The most choices a form is given. */
  public static final int MAX = 1000;

  private ModelLists() {}

  /**
   * The models of the provider service a form names, those {@code keep} accepts (it sees each
   * model as the provider describes it), sorted as the provider lists them.
   */
  public static List<Choice> models(FormView form, String service, Predicate<JsonNode> keep)
      throws NodeError {
    try (ProviderClient c = ProviderClient.forForm(form, service)) {
      return models(c, keep);
    }
  }

  /** As above, on a client of one's own. */
  public static List<Choice> models(ProviderClient c, Predicate<JsonNode> keep) throws NodeError {
    return switch (c.style()) {
      // OpenAI and the compatible servers: one page, {"data": [{"id"}]}
      case OPENAI -> pages(c, "/models", Map.of(), "data", null, null, keep, m -> {
                String id = text(m, "id");
                return id == null ? null : Choice.of(id);
              });
      // Anthropic: {"data": [{"id", "display_name"}], "has_more", "last_id"}, after_id for the next
      case ANTHROPIC ->
          pages(
              c,
              "/models",
              Map.of("limit", "1000"),
              "data",
              "after_id",
              a -> a.path("has_more").asBoolean(false) ? text(a, "last_id") : null,
              keep,
              m -> {
                String id = text(m, "id");
                return id == null ? null : new Choice(id, text(m, "display_name"), null);
              });
      // Gemini: {"models": [{"name": "models/x", "displayName"}], "nextPageToken"}
      case GEMINI ->
          pages(
              c,
              "/models",
              Map.of("pageSize", "1000"),
              "models",
              "pageToken",
              a -> text(a, "nextPageToken"),
              keep,
              m -> {
                String name = text(m, "name");
                if (name == null) {
                  return null;
                }
                String id = name.startsWith("models/") ? name.substring(7) : name;
                return new Choice(id, text(m, "displayName"), null);
              });
      // ElevenLabs: a bare array of {"model_id", "name"}
      case ELEVENLABS ->
          pages(
              c,
              "/v1/models",
              Map.of(),
              null,
              null,
              null,
              keep,
              m -> {
                String id = text(m, "model_id");
                return id == null ? null : new Choice(id, text(m, "name"), null);
              });
      // Bedrock lists its models on another host (the control plane), with other permissions.
      case BEDROCK ->
          throw new NodeError(
              "AWS Bedrock's models are not listed here: type the model id or inference profile,"
                  + " for example anthropic.claude-sonnet-4-5-20250929-v1:0");
    };
  }

  /**
   * Walks a paged list with a cursor: the items are at {@code itemsField} of each answer (null: the
   * answer is the array), the next page is asked with the query parameter {@code cursorParam} set
   * to what {@code next} reads from the answer (null or empty: the last page). Stops at {@link #MAX}
   * choices.
   */
  public static List<Choice> pages(
      ProviderClient c,
      String path,
      Map<String, String> query,
      String itemsField,
      String cursorParam,
      Function<JsonNode, String> next,
      Predicate<JsonNode> keep,
      Function<JsonNode, Choice> choice)
      throws NodeError {
    List<Choice> out = new ArrayList<>();
    String cursor = null;
    for (int page = 0; page < 50; page++) {
      Map<String, String> q = new LinkedHashMap<>(query);
      if (cursor != null) {
        q.put(cursorParam, cursor);
      }
      JsonNode a;
      try (KitAnswer answer = c.send(c.get(path, q))) {
        a = answer.json();
      }
      JsonNode items = itemsField == null ? a : a.path(itemsField);
      if (!items.isArray()) {
        throw new NodeError(
            "The list from " + c.base() + path + " is not understood: it has no list of items");
      }
      for (JsonNode m : items) {
        if (keep != null && !keep.test(m)) {
          continue;
        }
        Choice ch = choice.apply(m);
        if (ch != null) {
          out.add(ch);
          if (out.size() >= MAX) {
            return out;
          }
        }
      }
      cursor = next == null ? null : next.apply(a);
      if (cursor == null || cursor.isEmpty() || cursorParam == null) {
        return out;
      }
    }
    return out;
  }

  private static String text(JsonNode n, String field) {
    JsonNode v = n.path(field);
    return v.isString() ? v.asString() : null;
  }
}
