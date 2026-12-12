// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.modcron.node.NodeError;
import com.modcron.nodes.llm.provider.ApiStyle;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * An Agent's rounds against a stand-in model that asks for tools in a scripted order, in each API
 * style's own answer shapes, and a stand-in for the hand-over to the tools. No provider is called.
 */
class AgentLoopTest {
  static final JsonMapper JSON = JsonMapper.shared();

  static final ToolTalk.Tool WEATHER =
      new ToolTalk.Tool(
          "get_weather",
          "Current weather for a city",
          ToolArgs.schema(List.of(new ToolArgs.Param("city", "string", true, "The city, in English"))));

  static final ToolTalk.Tool TICKET =
      new ToolTalk.Tool(
          "file_ticket",
          "Files a ticket",
          ToolArgs.schema(
              List.of(
                  new ToolArgs.Param("title", "string", true, null),
                  new ToolArgs.Param("priority", "integer", false, null))));

  static JsonNode json(String s) {
    return JSON.readTree(s.replace('\'', '"'));
  }

  /** A model that answers from a script, keeping every request body it was sent. */
  static final class Script implements AgentLoop.Model {
    final ApiStyle style;
    final List<JsonNode> answers;
    final List<ObjectNode> sent = new ArrayList<>();
    final List<Duration> lefts = new ArrayList<>();
    final Runnable eachCall;

    Script(ApiStyle style, Runnable eachCall, String... answers) {
      this.style = style;
      this.eachCall = eachCall;
      this.answers = new ArrayList<>();
      for (String a : answers) {
        this.answers.add(json(a));
      }
    }

    @Override
    public JsonNode ask(Call call, List<ToolTalk.Tool> tools, Duration timeLeft) throws NodeError {
      lefts.add(timeLeft);
      sent.add(AgentLoop.body(style, call, tools));
      eachCall.run();
      return answers.get(sent.size() - 1);
    }
  }

  /** The hand-over's stand-in: answers every call with its tool's name and arguments. */
  static final class Echo implements AgentLoop.Tools {
    final List<List<ToolTalk.Use>> rounds = new ArrayList<>();

    @Override
    public List<ToolTalk.Outcome> run(List<ToolTalk.Use> uses, Duration timeLeft) {
      rounds.add(uses);
      List<ToolTalk.Outcome> out = new ArrayList<>();
      for (ToolTalk.Use u : uses) {
        out.add(new ToolTalk.Outcome(u, u.name() + " " + u.arguments(), false));
      }
      return out;
    }
  }

  static Call start(String prompt) {
    return new Call(
        "m-1", "Be brief", List.of(new Call.Turn("user", prompt)), null, null, null, null, null, List.of(), null,
        Call.Format.TEXT, null, null, null, null);
  }

  final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-11T02:00:00Z"));

  AgentLoop loop(ApiStyle s, Script model, AgentLoop.Tools tools, int rounds) throws NodeError {
    return new AgentLoop(
        s, List.of(WEATHER, TICKET), model, tools, (bytes, chars) -> {}, new AgentLoop.Bounds(rounds, Duration.ofMinutes(5), null),
        now::get);
  }

  // ---------------------------------------------------------------- the four API styles

  @Test
  void openAiOffersTheToolsAndSendsTheCallAndItsResultBack() throws Exception {
    Script model =
        new Script(
            ApiStyle.OPENAI,
            () -> {},
            "{'choices':[{'message':{'role':'assistant','content':null,'reasoning_content':'think',"
                + "'tool_calls':[{'id':'call_1','type':'function','function':{'name':'get_weather',"
                + "'arguments':'{\\'city\\':\\'Hamburg\\'}'}}]},'finish_reason':'tool_calls'}],"
                + "'usage':{'prompt_tokens':10,'completion_tokens':5}}",
            "{'choices':[{'message':{'role':'assistant','content':'Rainy.'},'finish_reason':'stop'}],"
                + "'usage':{'prompt_tokens':20,'completion_tokens':2}}");
    Echo tools = new Echo();
    ArrayNode earlier = JSON.createArrayNode();
    earlier.addObject().put("role", "user").put("content", "Weather?");
    AgentLoop.Result r = loop(ApiStyle.OPENAI, model, tools, 10).run(start("Weather?"), earlier);

    assertEquals("Rainy.", r.answer().text());
    assertEquals(2, r.rounds());
    assertEquals(37, r.inputTokens() + r.outputTokens());
    JsonNode first = model.sent.get(0);
    assertEquals("get_weather", first.at("/tools/0/function/name").asString());
    assertEquals("string", first.at("/tools/0/function/parameters/properties/city/type").asString());
    JsonNode second = model.sent.get(1).path("messages");
    assertEquals("system", second.at("/0/role").asString());
    assertEquals("assistant", second.at("/2/role").asString());
    assertEquals("call_1", second.at("/2/tool_calls/0/id").asString());
    assertEquals("think", second.at("/2/reasoning_content").asString(), "DeepSeek's reasoning is sent back");
    assertEquals("tool", second.at("/3/role").asString());
    assertEquals("call_1", second.at("/3/tool_call_id").asString());
    assertEquals("get_weather {\"city\":\"Hamburg\"}", second.at("/3/content").asString());
    assertEquals(1, r.calls().size());
    assertEquals("get_weather", r.calls().getFirst().tool());
    assertEquals(4, r.messages().size(), "the prompt, call, result and answer: " + r.messages());
  }

  @Test
  void anthropicSendsItsThinkingBlocksBackAsTheyCameAndMarksErrors() throws Exception {
    Script model =
        new Script(
            ApiStyle.ANTHROPIC,
            () -> {},
            "{'content':[{'type':'thinking','thinking':'hm','signature':'sig-1'},"
                + "{'type':'text','text':'Let me look.'},"
                + "{'type':'tool_use','id':'toolu_1','name':'get_weather','input':{'city':'Kiel'}},"
                + "{'type':'tool_use','id':'toolu_2','name':'get_weather','input':{'town':'Kiel'}}],"
                + "'stop_reason':'tool_use','usage':{'input_tokens':3,'output_tokens':4}}",
            "{'content':[{'type':'text','text':'Sunny.'}],'stop_reason':'end_turn',"
                + "'usage':{'input_tokens':3,'output_tokens':4}}");
    Echo tools = new Echo();
    AgentLoop.Result r = loop(ApiStyle.ANTHROPIC, model, tools, 10).run(start("Weather?"), JSON.createArrayNode());

    assertEquals("Sunny.", r.answer().text());
    assertEquals("get_weather", model.sent.get(0).at("/tools/0/name").asString());
    assertTrue(model.sent.get(0).at("/tools/0/input_schema").isObject());
    JsonNode m = model.sent.get(1).path("messages");
    assertEquals("sig-1", m.at("/1/content/0/signature").asString(), "the thinking block goes back whole");
    JsonNode results = m.at("/2/content");
    assertEquals("toolu_1", results.at("/0/tool_use_id").asString());
    assertFalse(results.at("/0/is_error").asBoolean(false));
    assertTrue(results.at("/1/is_error").asBoolean(), "the call with a wrong argument is an error");
    assertTrue(results.at("/1/content").asString().contains("'city' is required"), results.toString());
    assertEquals(1, tools.rounds.getFirst().size(), "only the good call is handed over");
  }

  @Test
  void geminiSendsItsThoughtSignaturesBackAndNeverAnIdItMadeUp() throws Exception {
    Script model =
        new Script(
            ApiStyle.GEMINI,
            () -> {},
            "{'candidates':[{'content':{'role':'model','parts':[{'functionCall':{'name':'get_weather',"
                + "'args':{'city':'Bonn'}},'thoughtSignature':'ts-1'}]},'finishReason':'STOP'}]}",
            "{'candidates':[{'content':{'role':'model','parts':[{'text':'Foggy.'}]},'finishReason':'STOP'}]}");
    AgentLoop.Result r = loop(ApiStyle.GEMINI, model, new Echo(), 10).run(start("Weather?"), JSON.createArrayNode());

    assertEquals("Foggy.", r.answer().text());
    JsonNode decl = model.sent.get(0).at("/tools/0/functionDeclarations/0");
    assertEquals("get_weather", decl.path("name").asString());
    assertTrue(decl.path("parameters").isMissingNode(), "as JSON Schema, not Gemini's OpenAPI subset");
    assertEquals("string", decl.at("/parametersJsonSchema/properties/city/type").asString());
    JsonNode contents = model.sent.get(1).path("contents");
    assertEquals("ts-1", contents.at("/1/parts/0/thoughtSignature").asString());
    JsonNode fr = contents.at("/2/parts/0/functionResponse");
    assertEquals("get_weather", fr.path("name").asString());
    assertTrue(fr.path("id").isMissingNode());
    assertTrue(fr.at("/response/output").asString().contains("Bonn"));
  }

  @Test
  void anArrayParameterOfAnyItemsIsOfferedAsJsonSchemaToEveryStyle() {
    ObjectNode schema = ToolArgs.schema(List.of(new ToolArgs.Param("tags", "array", true, "Tags")));
    assertEquals("{}", schema.at("/properties/tags/items").toString(), "items of any type");
    ToolTalk.Tool t = new ToolTalk.Tool("tag_it", "Tags a thing", schema);
    for (ApiStyle s : List.of(ApiStyle.OPENAI, ApiStyle.ANTHROPIC, ApiStyle.GEMINI, ApiStyle.BEDROCK)) {
      ObjectNode body = JSON.createObjectNode();
      ToolTalk.of(s).offer(body, List.of(t));
      String path = switch (s) {
        case OPENAI -> "/tools/0/function/parameters";
        case ANTHROPIC -> "/tools/0/input_schema";
        case GEMINI -> "/tools/0/functionDeclarations/0/parametersJsonSchema";
        case BEDROCK -> "/toolConfig/tools/0/toolSpec/inputSchema/json";
        default -> throw new IllegalStateException();
      };
      assertEquals("{}", body.at(path + "/properties/tags/items").toString(), s + ": the array's items as given");
    }
  }

  @Test
  void aToolNameStartsWithALetterOrUnderscoreForEveryProvider() {
    for (String ok : List.of("get_weather", "_private", "a", "Read-File2")) {
      assertTrue(ToolArgs.TOOL_NAME.matcher(ok).matches(), ok);
    }
    for (String no : List.of("2fetch", "-x", "get weather", "", "a".repeat(65), "wetter.heute")) {
      assertFalse(ToolArgs.TOOL_NAME.matcher(no).matches(), no);
    }
    var problems = new AgentTool().validate(
        new AgentTool.Config("2fetch", "Fetches", List.of(), null, null), null);
    assertTrue(problems.getFirst().toString().contains("starts with a letter or '_'"), problems.toString());
  }

  @Test
  void bedrockOffersToolSpecsAndAnswersWithToolResults() throws Exception {
    Script model =
        new Script(
            ApiStyle.BEDROCK,
            () -> {},
            "{'output':{'message':{'role':'assistant','content':[{'toolUse':{'toolUseId':'tu-1',"
                + "'name':'file_ticket','input':{'title':'Broken','priority':'high'}}}]}},'stopReason':'tool_use',"
                + "'usage':{'inputTokens':1,'outputTokens':1}}",
            "{'output':{'message':{'role':'assistant','content':[{'text':'Filed.'}]}},'stopReason':'end_turn',"
                + "'usage':{'inputTokens':1,'outputTokens':1}}");
    Echo tools = new Echo();
    AgentLoop.Result r = loop(ApiStyle.BEDROCK, model, tools, 10).run(start("File it"), JSON.createArrayNode());

    assertEquals("Filed.", r.answer().text());
    assertEquals("file_ticket", model.sent.get(0).at("/toolConfig/tools/1/toolSpec/name").asString());
    JsonNode tr = model.sent.get(1).at("/messages/2/content/0/toolResult");
    assertEquals("tu-1", tr.path("toolUseId").asString());
    assertEquals("error", tr.path("status").asString());
    assertTrue(tr.at("/content/0/text").asString().contains("'priority' must be an integer"));
    assertTrue(tools.rounds.isEmpty(), "a call that does not fit is never handed over");
  }

  // ---------------------------------------------------------------- bounds and refusals

  static String openAiCall(String id, String tool, String args) {
    return "{'choices':[{'message':{'role':'assistant','content':null,'tool_calls':[{'id':'" + id
        + "','type':'function','function':{'name':'" + tool + "','arguments':'" + args.replace("'", "\\'")
        + "'}}]},'finish_reason':'tool_calls'}],'usage':{'prompt_tokens':100,'completion_tokens':100}}";
  }

  @Test
  void theLastRoundStopsWithTheCallsSoFarAndRunsNoMoreTools() throws Exception {
    Script model =
        new Script(
            ApiStyle.OPENAI,
            () -> {},
            openAiCall("a", "get_weather", "{'city':'A'}"),
            openAiCall("b", "get_weather", "{'city':'B'}"),
            openAiCall("c", "get_weather", "{'city':'C'}"));
    Echo tools = new Echo();
    AgentLoop.Stopped s =
        assertThrows(
            AgentLoop.Stopped.class,
            () -> loop(ApiStyle.OPENAI, model, tools, 3).run(start("Go"), JSON.createArrayNode()));
    assertEquals("The agent used all 3 rounds without an answer (it still asked for get_weather)", s.getMessage());
    assertEquals(2, s.calls.size());
    assertEquals(2, tools.rounds.size());
  }

  @Test
  void runningOutOfTimeStopsBeforeTheNextRound() throws Exception {
    Script model =
        new Script(
            ApiStyle.OPENAI,
            () -> now.set(now.get().plusSeconds(400)),
            openAiCall("a", "get_weather", "{'city':'A'}"));
    AgentLoop.Stopped s =
        assertThrows(
            AgentLoop.Stopped.class,
            () -> loop(ApiStyle.OPENAI, model, new Echo(), 10).run(start("Go"), JSON.createArrayNode()));
    assertEquals("The agent ran out of time (5 min) before round 2", s.getMessage());
    assertEquals(1, s.calls.size());
  }

  @Test
  void eachModelCallGetsOnlyWhatIsLeftOfTheRunsTimeLimit() throws Exception {
    // a model call after slow tools must not wait the whole limit again
    Script model =
        new Script(
            ApiStyle.OPENAI,
            () -> {},
            openAiCall("a", "get_weather", "{'city':'A'}"),
            "{'choices':[{'message':{'role':'assistant','content':'ok'}}]}");
    AgentLoop.Tools slow =
        (uses, left) -> {
          now.set(now.get().plusSeconds(250)); // the tools took 250 s of the 300 s
          return List.of(new ToolTalk.Outcome(uses.getFirst(), "done", false));
        };
    new AgentLoop(
            ApiStyle.OPENAI, List.of(WEATHER), model, slow, (bytes, chars) -> {},
            new AgentLoop.Bounds(10, Duration.ofSeconds(300), null), now::get)
        .run(start("Go"), JSON.createArrayNode());
    assertEquals(List.of(Duration.ofSeconds(300), Duration.ofSeconds(50)), model.lefts);
  }

  @Test
  void aStopDuringTheToolWaitLetsGoOfTheHeldResultsAndIsLetThrough() throws Exception {
    // review: a reset, deploy or stop ends the engine's wait with WaitCancelled; the results held
    // so far are let go (ended() in the loop's finally) and the cancel goes on up to the engine
    Script model =
        new Script(ApiStyle.OPENAI, () -> {}, openAiCall("a", "get_weather", "{'city':'A'}"));
    ToolCallsHeldTest.Counted memory = new ToolCallsHeldTest.Counted(10_000_000);
    ToolCalls.Held held = new ToolCalls.Held(memory);
    AgentLoop.Tools stopped =
        new AgentLoop.Tools() {
          @Override
          public List<ToolTalk.Outcome> run(List<ToolTalk.Use> uses, Duration left) {
            assertTrue(held.hold("x".repeat(100_000))); // one call answered before the stop
            throw new com.modcron.node.WaitCancelled("The flow was deployed again");
          }

          @Override
          public void settled() {
            held.release();
          }

          @Override
          public void ended() {
            held.close();
          }
        };
    AgentLoop l = new AgentLoop(
        ApiStyle.OPENAI, List.of(WEATHER), model, stopped, (bytes, chars) -> {},
        new AgentLoop.Bounds(10, Duration.ofSeconds(300), null), now::get);
    assertThrows(com.modcron.node.WaitCancelled.class, () -> l.run(start("Go"), JSON.createArrayNode()));
    assertEquals(0, memory.held.get(), "nothing is held after the stop");
    assertTrue(held.hold("late answer"), "a late answer is taken and dropped");
    assertEquals(0, memory.held.get(), "and holds nothing");
  }

  @Test
  void aToolTurnOfOneLongStringIsCountedAsTheTextItIsNotTwelveTimes() throws Exception {
    // 16 results of 256 KiB (4 MB of text) were counted as 48 MiB
    ObjectNode turn = JSON.createObjectNode().put("role", "tool").put("tool_call_id", "c1")
        .put("content", "x".repeat(256 * 1024));
    List<Call.Turn> turns = new ArrayList<>();
    for (int i = 0; i < 16; i++) {
      turns.add(new Call.Turn("tool", null, List.of(), turn));
    }
    long bytes = AgentLoop.memory(turns);
    assertTrue(bytes >= 16L * 2 * 256 * 1024, "at least the text, two bytes a character: " + bytes);
    assertTrue(bytes < 16L * 3 * 256 * 1024, "not much more than the text: " + bytes);
    long printed = turn.toString().length() * 16L;
    assertTrue(Math.abs(AgentLoop.size(turns) - printed) <= 16, "counted about as printed: " + AgentLoop.size(turns) + " vs " + printed);
  }

  @Test
  void aTokenBudgetStopsAfterTheRoundThatPassedIt() throws Exception {
    Script model =
        new Script(ApiStyle.OPENAI, () -> {}, openAiCall("a", "get_weather", "{'city':'A'}"));
    AgentLoop l =
        new AgentLoop(
            ApiStyle.OPENAI, List.of(WEATHER), model, new Echo(), (bytes, chars) -> {},
            new AgentLoop.Bounds(10, Duration.ofMinutes(5), 150L), now::get);
    AgentLoop.Stopped s = assertThrows(AgentLoop.Stopped.class, () -> l.run(start("Go"), JSON.createArrayNode()));
    assertEquals("The agent used 200 tokens, over its budget of 150, in 1 round", s.getMessage());
  }

  @Test
  void aConversationTooLargeIsRefusedInTheRoomsWords() throws Exception {
    Script model = new Script(ApiStyle.OPENAI, () -> {}, openAiCall("a", "get_weather", "{'city':'A'}"));
    AgentLoop l =
        new AgentLoop(
            ApiStyle.OPENAI, List.of(WEATHER), model, new Echo(),
            (bytes, chars) -> {
              if (chars > 20) {
                throw new NodeError("The conversation is " + chars + " characters: too large");
              }
            },
            new AgentLoop.Bounds(10, Duration.ofMinutes(5), null), now::get);
    NodeError e = assertThrows(NodeError.class, () -> l.run(start("Go"), JSON.createArrayNode()));
    assertTrue(e.getMessage().startsWith("The conversation is "), e.getMessage());
    assertEquals(1, model.sent.size(), "the second call is never sent");
  }

  @Test
  void anUnknownToolAndBadJsonAreAnsweredToTheModelNotHandedOver() throws Exception {
    Script model =
        new Script(
            ApiStyle.OPENAI,
            () -> {},
            "{'choices':[{'message':{'role':'assistant','content':null,'tool_calls':["
                + "{'id':'x','type':'function','function':{'name':'rm_rf','arguments':'{}'}},"
                + "{'id':'y','type':'function','function':{'name':'get_weather','arguments':'{nope'}}]}}]}",
            "{'choices':[{'message':{'role':'assistant','content':'Sorry.'}}]}");
    Echo tools = new Echo();
    AgentLoop.Result r = loop(ApiStyle.OPENAI, model, tools, 10).run(start("Go"), JSON.createArrayNode());
    assertTrue(tools.rounds.isEmpty());
    JsonNode m = model.sent.get(1).path("messages");
    assertEquals(
        "Error: There is no tool named 'rm_rf'. The tools are: get_weather, file_ticket", m.at("/3/content").asString());
    assertEquals("Error: Not called: The arguments are not valid JSON", m.at("/4/content").asString());
    assertTrue(r.calls().get(0).error());
  }

  @Test
  void callsInOneRoundGoTogetherAndALostResultIsNeverAskedAgain() throws Exception {
    Script model =
        new Script(
            ApiStyle.ANTHROPIC,
            () -> {},
            "{'content':[{'type':'tool_use','id':'t1','name':'get_weather','input':{'city':'A'}},"
                + "{'type':'tool_use','id':'t2','name':'file_ticket','input':{'title':'T'}}],'stop_reason':'tool_use'}",
            "{'content':[{'type':'text','text':'Done.'}],'stop_reason':'end_turn'}");
    List<List<ToolTalk.Use>> seen = new ArrayList<>();
    AgentLoop.Tools onlyFirst =
        (uses, left) -> {
          seen.add(uses);
          return List.of(new ToolTalk.Outcome(uses.getFirst(), "ok", false));
        };
    AgentLoop.Result r =
        new AgentLoop(
                ApiStyle.ANTHROPIC, List.of(WEATHER, TICKET), model, onlyFirst, (bytes, chars) -> {},
                new AgentLoop.Bounds(10, Duration.ofMinutes(5), null), now::get)
            .run(start("Go"), JSON.createArrayNode());
    assertEquals(1, seen.size());
    assertEquals(2, seen.getFirst().size(), "both calls of the round in one hand-over");
    JsonNode results = model.sent.get(1).at("/messages/2/content");
    assertEquals("file_ticket may have been carried out; its result was lost", results.at("/1/content").asString());
    assertTrue(results.at("/1/is_error").asBoolean());
    assertEquals("Done.", r.answer().text());
  }

  @Test
  void moreThanSixteenCallsInARoundAreRefusedPastTheSixteenth() throws Exception {
    StringBuilder calls = new StringBuilder();
    for (int i = 0; i < 18; i++) {
      calls.append(i == 0 ? "" : ",")
          .append("{'type':'tool_use','id':'t")
          .append(i)
          .append("','name':'get_weather','input':{'city':'C'}}");
    }
    Script model =
        new Script(
            ApiStyle.ANTHROPIC,
            () -> {},
            "{'content':[" + calls + "],'stop_reason':'tool_use'}",
            "{'content':[{'type':'text','text':'ok'}],'stop_reason':'end_turn'}");
    Echo tools = new Echo();
    loop(ApiStyle.ANTHROPIC, model, tools, 10).run(start("Go"), JSON.createArrayNode());
    assertEquals(16, tools.rounds.getFirst().size());
    assertTrue(
        model.sent.get(1).at("/messages/2/content/17/content").asString().contains("at most 16 tool calls"));
  }

  // ---------------------------------------------------------------- the conversation in the message

  @Test
  void aConversationGoesOnFromItsMessagesInTheSameStyleAsItCameAndRebuiltInAnother() throws Exception {
    Script model =
        new Script(
            ApiStyle.ANTHROPIC,
            () -> {},
            "{'content':[{'type':'thinking','thinking':'x','signature':'s'},"
                + "{'type':'tool_use','id':'t1','name':'get_weather','input':{'city':'A'}}],'stop_reason':'tool_use'}",
            "{'content':[{'type':'text','text':'Cloudy.'}],'stop_reason':'end_turn'}");
    AgentLoop.Result first = loop(ApiStyle.ANTHROPIC, model, new Echo(), 10).run(start("Go"), JSON.createArrayNode());
    ArrayNode messages = first.messages();
    // the next turn starts from the user prompt and those messages
    List<Call.Turn> same = AgentLoop.turns(ApiStyle.ANTHROPIC, messages);
    assertEquals("s", same.get(0).raw().at("/content/0/signature").asString(), "as it came, thinking and all");
    assertEquals("tool_result", same.get(1).raw().at("/content/0/type").asString());

    List<Call.Turn> other = AgentLoop.turns(ApiStyle.OPENAI, messages);
    assertEquals("get_weather", other.get(0).raw().at("/tool_calls/0/function/name").asString());
    assertEquals("{\"city\":\"A\"}", other.get(0).raw().at("/tool_calls/0/function/arguments").asString());
    assertEquals("t1", other.get(1).raw().path("tool_call_id").asString());
    assertEquals("Cloudy.", other.get(2).text());
  }
}
