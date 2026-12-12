// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.configuration.Connection;
import com.modcron.engine.configuration.Flow;
import com.modcron.engine.configuration.Node;
import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.node.Triggerable;
import com.modcron.nodes.llm.provider.LlmProvider;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Agent, Agent Tools and Tool Results in a real engine (Node API 0.10), against a stand-in model
 * server that asks for tools in a scripted order: the worked examples of design-agent.md §1, small.
 */
class AgentFlowTest {
  static final JsonMapper JSON = JsonMapper.shared();
  static final Map<String, BlockingQueue<Message>> SEEN = new ConcurrentHashMap<>();
  static final Semaphore GATE = new Semaphore(0);

  static BlockingQueue<Message> seen(String node) {
    return SEEN.computeIfAbsent(node, k -> new LinkedBlockingQueue<>());
  }

  /** Starts a flow by hand. */
  @NodeType(id = "t-manual", name = "Manual", category = "triggers")
  public static class Manual implements TriggerNode<Manual.Config>, Triggerable<Manual.Config> {
    public record Config(String note) {}

    @Override
    public void start(TriggerHost<Config> host) {}

    @Override
    public void trigger(TriggerHost<Config> host, JsonNode payload) {
      host.emit("out", host.newMessage(payload));
    }
  }

  /** Keeps what reaches it. */
  @NodeType(id = "t-collect", name = "Collect", outputs = {})
  public static class Collect implements ProcessNode<Collect.Config> {
    public record Config(String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      seen(host.node().id()).add(in);
      return Outputs.none();
    }
  }

  /** A stand-in weather service: {city} → {city, temp, sky}; city "Nowhere" fails in words. */
  @NodeType(id = "t-weather", name = "Weather", workers = 32) // a held call must not queue the others here
  public static class Weather implements ProcessNode<Weather.Config> {
    public record Config(@Field(label = "Hold") Boolean hold) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
      seen(host.node().id()).add(in);
      if (Boolean.TRUE.equals(host.config().hold())) {
        GATE.tryAcquire(20, TimeUnit.SECONDS);
      }
      String city = in.payload().path("city").asString("");
      if (city.equals("Nowhere")) {
        throw new NodeError("No weather station near Nowhere");
      }
      return Outputs.to(
          "out", in.withPayload(JSON.createObjectNode().put("city", city).put("temp", 6).put("sky", "rain")));
    }
  }

  FakeService fake;
  Engine engine;

  @BeforeEach
  void up() throws IOException {
    SEEN.clear();
    GATE.drainPermits();
    fake = FakeService.start();
    engine =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(
                Agent.class, AgentTool.class, ToolResult.class, LlmProvider.class, Manual.class,
                Collect.class, Weather.class)
            .build();
    engine.start();
    engine.configure()
        .putService("default", "llm", "llm-provider", JSON.readTree(
            "{\"preset\":\"custom\",\"style\":\"openai\",\"baseUrl\":\"" + fake.base() + "/v1\"}"));
  }

  @AfterEach
  void down() {
    engine.close();
    fake.close();
  }

  /** The stand-in model: the answers in order, one per call. */
  void script(String... answers) {
    AtomicInteger n = new AtomicInteger();
    fake.on(
        "POST",
        "/v1/chat/completions",
        s -> Answer.json(answers[Math.min(n.getAndIncrement(), answers.length - 1)].replace('\'', '"')));
  }

  static String calls(String... idToolArgs) {
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < idToolArgs.length; i += 3) {
      b.append(i == 0 ? "" : ",").append("{'id':'").append(idToolArgs[i])
          .append("','type':'function','function':{'name':'").append(idToolArgs[i + 1])
          .append("','arguments':'").append(idToolArgs[i + 2].replace("'", "\\'")).append("'}}");
    }
    return "{'choices':[{'message':{'role':'assistant','content':null,'tool_calls':[" + b
        + "]},'finish_reason':'tool_calls'}],'usage':{'prompt_tokens':10,'completion_tokens':5}}";
  }

  static String answer(String text) {
    return "{'model':'m-1','choices':[{'message':{'role':'assistant','content':'" + text
        + "'},'finish_reason':'stop'}],'usage':{'prompt_tokens':20,'completion_tokens':3}}";
  }

  JsonNode sent(int i) {
    return JSON.readTree(fake.seen().get(i).text());
  }

  static Node node(String id, String type, String config) {
    return new Node(id, null, id, type, JSON.readTree(config.replace('\'', '"')), null, null);
  }

  static Connection wire(String from, String output, String to) {
    return new Connection(from + "-" + output + "-" + to, new Connection.From(from, output), new Connection.To(to));
  }

  /** manual → agent (tools picked by node id) → got / err. */
  static Flow chat(String ns, String agentConfig) {
    return new Flow(
        "f-chat-" + ns, ns, "chat", "",
        List.of(
            node("m", "t-manual", "{}"),
            node("a", "agent", agentConfig),
            node("got", "t-collect", "{}"),
            node("err", "t-collect", "{}")),
        List.of(wire("m", "out", "a"), wire("a", "out", "got"), wire("a", "error", "err")),
        List.of());
  }

  static String agent(String tools, String more) {
    return "{'provider':'llm','model':'m-1','systemPrompt':'Use the tools.','userPrompt':'{{payload.question}}',"
        + "'tools':" + tools + more + "}";
  }

  /** Agent Tool → Weather → Tool Result; the weather's error output → a Tool Result that says it is one. */
  static Flow weatherTool(String ns, String id, String name, String toolExtra, String weatherConfig) {
    return new Flow(
        "f-" + id, ns, "tool " + name, "",
        List.of(
            node(id, "agent-tool",
                "{'name':'" + name + "','description':'Current weather for a city','parameters':"
                    + "[{'name':'city','type':'string','required':true,'description':'The city'}]" + toolExtra + "}"),
            node(id + "-w", "t-weather", weatherConfig),
            node(id + "-r", "tool-result", "{}"),
            node(id + "-e", "tool-result", "{'isError':'always'}"),
            node(id + "-answered", "t-collect", "{}"),
            node(id + "-late", "t-collect", "{}")),
        List.of(
            wire(id, "out", id + "-w"),
            wire(id + "-w", "out", id + "-r"),
            wire(id + "-w", "error", id + "-e"),
            wire(id + "-r", "answered", id + "-answered"),
            wire(id + "-r", "nobody-waiting", id + "-late")),
        List.of());
  }

  void deploy(Flow... flows) {
    for (Flow f : flows) {
      engine.configure().putFlow(f);
    }
    try {
      engine.configure().deploy("test");
    } catch (com.modcron.engine.DraftInvalid e) {
      throw new AssertionError(e.problems().toString(), e);
    }
  }

  Message trigger(String ns, String node, String payload, String collector) throws Exception {
    engine.operate().trigger(ns, node, JSON.readTree(payload), null, null);
    Message m = seen(collector).poll(20, TimeUnit.SECONDS);
    if (m == null) {
      throw new AssertionError("Nothing reached " + collector + "; err: " + seen("err").peek());
    }
    return m;
  }

  @Test
  void aChatLooksTheWeatherUpThroughAToolFlowAndAnswers() throws Exception {
    script(calls("c1", "get_weather", "{'city':'Hamburg'}"), answer("Rainy, 6 degrees."));
    deploy(chat("default", agent("['tw']", "")), weatherTool("default", "tw", "get_weather", "", "{}"));
    Message got = trigger("default", "m", "{\"question\":\"Weather in Hamburg?\"}", "got");

    assertThat(got.payload().path("answer").asString()).isEqualTo("Rainy, 6 degrees.");
    assertThat(got.payload().at("/toolCalls/0/tool").asString()).isEqualTo("get_weather");
    // the model was offered the tool as its Agent Tool describes it
    assertThat(sent(0).at("/tools/0/function/name").asString()).isEqualTo("get_weather");
    assertThat(sent(0).at("/tools/0/function/parameters/required/0").asString()).isEqualTo("city");
    // the tool's result reached the model as text, the Weather's JSON
    JsonNode toolTurn = sent(1).at("/messages/3");
    assertThat(toolTurn.path("role").asString()).isEqualTo("tool");
    assertThat(JSON.readTree(toolTurn.path("content").asString()).path("sky").asString()).isEqualTo("rain");
    // the tool's flow got the arguments as its payload, in the run's own trace, after the Agent's call
    Message atTool = seen("tw-w").poll(1, TimeUnit.SECONDS);
    assertThat(atTool.payload().path("city").asString()).isEqualTo("Hamburg");
    assertThat(atTool.traceId()).isEqualTo(got.traceId());
    assertThat(atTool.history().stream().map(h -> h.nodeId() + "/" + h.output()).toList())
        .containsSubsequence("m/out", "a/call");
    assertThat(seen("tw-answered").poll(5, TimeUnit.SECONDS)).isNotNull();
  }

  @Test
  void twoCallsInOneRoundGoOutTogetherAndBothResultsComeBack() throws Exception {
    script(
        calls("c1", "get_weather", "{'city':'Hamburg'}", "c2", "get_weather", "{'city':'Oslo'}"),
        answer("Both rainy."));
    deploy(chat("default", agent("['tw']", "")), weatherTool("default", "tw", "get_weather", "", "{}"));
    Message got = trigger("default", "m", "{\"question\":\"Hamburg and Oslo?\"}", "got");

    assertThat(got.payload().path("answer").asString()).isEqualTo("Both rainy.");
    List<String> results = new ArrayList<>();
    for (JsonNode m : sent(1).path("messages")) {
      if (m.path("role").asString().equals("tool")) {
        results.add(m.path("tool_call_id").asString() + "=" + JSON.readTree(m.path("content").asString()).path("city").asString());
      }
    }
    // each call got its own result, though both share one trace
    assertThat(results).containsExactly("c1=Hamburg", "c2=Oslo");
  }

  @Test
  void aToolsErrorGoesToTheModelInWordsAndTheRunGoesOn() throws Exception {
    script(calls("c1", "get_weather", "{'city':'Nowhere'}"), answer("No data for Nowhere."));
    deploy(chat("default", agent("['tw']", "")), weatherTool("default", "tw", "get_weather", "", "{}"));
    Message got = trigger("default", "m", "{\"question\":\"Nowhere?\"}", "got");

    assertThat(got.payload().path("answer").asString()).isEqualTo("No data for Nowhere.");
    assertThat(got.payload().at("/toolCalls/0/error").asString()).isEqualTo("No weather station near Nowhere");
    assertThat(sent(1).at("/messages/3/content").asString()).contains("No weather station near Nowhere");
  }

  @Test
  void aToolWithNoResultInItsTimeLimitIsSaidSoAndItsLateResultGoesNowhere() throws Exception {
    script(calls("c1", "get_weather", "{'city':'Hamburg'}"), answer("The weather tool is slow."));
    deploy(
        chat("default", agent("['tw']", "")),
        weatherTool("default", "tw", "get_weather", ",'timeLimitSeconds':1", "{'hold':true}"));
    Message got = trigger("default", "m", "{\"question\":\"Weather?\"}", "got");

    assertThat(got.payload().at("/toolCalls/0/error").asString()).isEqualTo("get_weather gave no result within 1 s");
    GATE.release();
    // the tool did run, so its late result is not an error: it goes on by nobody-waiting
    assertThat(seen("tw-late").poll(10, TimeUnit.SECONDS)).isNotNull();
    assertThat(seen("tw-answered")).isEmpty();
  }

  @Test
  void aDeployWhileAToolIsOutIsNeverRunAgainAndTheLateResultGoesNowhere() throws Exception {
    // the owed check: the engine's wait is ended by the deploy (WaitCancelled); the message, if
    // taken again, is refused in words by the run's mark; the model is not asked again and the
    // tool is not called again; the tool's late result goes on by nobody-waiting
    script(calls("c1", "get_weather", "{'city':'Hamburg'}"), answer("Should not be asked."));
    Flow tool = weatherTool("default", "tw", "get_weather", "", "{'hold':true}");
    deploy(chat("default", agent("['tw']", "")), tool);
    engine.operate().trigger("default", "m", JSON.readTree("{\"question\":\"Weather?\"}"), null, null);
    assertThat(seen("tw-w").poll(10, TimeUnit.SECONDS)).as("the tool is out").isNotNull();

    // a deploy that changes the Agent
    deploy(chat("default", agent("['tw']", ",'systemPrompt':'Use the tools, briefly.'")), tool);

    Message refused = seen("err").poll(10, TimeUnit.SECONDS);
    Message answered = seen("got").poll(1, TimeUnit.SECONDS);
    System.out.println("deploy while a tool is out: err=" + (refused == null ? null : refused.error().what())
        + ", got=" + (answered == null ? null : answered.payload()));
    assertThat(answered).as("never answered as if nothing happened").isNull();
    // the meaning, not the words (the engine's or the Agent's mark's, whichever refuses first):
    // the message left by the error output, and nothing below was done twice
    assertThat(refused).as("the cut run leaves by the error output").isNotNull();
    GATE.release();
    // the tool's flow finishes; its run was cut, so nobody waits for its result: the Tool Result
    // must send it on by nobody-waiting, never by answered (the engine ends the calls of a handler
    // it ends)
    Message late = seen("tw-late").poll(10, TimeUnit.SECONDS);
    Message answeredLate = seen("tw-answered").poll(1, TimeUnit.SECONDS);
    System.out.println("deploy while a tool is out: the late result went by "
        + (late != null ? "nobody-waiting" : answeredLate != null ? "answered (a cut run's call still held)" : "neither"));
    assertThat(answeredLate).as("the late result answered no one").isNull();
    assertThat(late).as("the late result goes on by nobody-waiting").isNotNull();
    Thread.sleep(500);
    assertThat(fake.seen()).as("the model was asked once").hasSize(1);
    assertThat(seen("tw-w")).as("the tool was called once").isEmpty();
  }

  @Test
  void argumentsThatDoNotFitAreAnsweredToTheModelAndTheToolsFlowNeverRuns() throws Exception {
    script(calls("c1", "get_weather", "{'town':'Hamburg'}"), answer("Sorry."));
    deploy(chat("default", agent("['tw']", "")), weatherTool("default", "tw", "get_weather", "", "{}"));
    Message got = trigger("default", "m", "{\"question\":\"Weather?\"}", "got");

    assertThat(got.payload().at("/toolCalls/0/error").asString())
        .isEqualTo("Not called: The argument 'city' is required. There is no argument 'town'.");
    assertThat(seen("tw-w")).isEmpty();
  }

  @Test
  void anotherNamespacesToolIsReachedOnlyWhenItIsOpen() throws Exception {
    engine.configure().createNamespace("b", "b", Map.of());
    script(calls("c1", "get_weather", "{'city':'Hamburg'}"), answer("Rainy."));
    deploy(
        chat("default", agent("['open']", "")),
        weatherTool("b", "open", "get_weather", ",'fromOtherNamespaces':true", "{}"),
        weatherTool("b", "closed", "get_weather_b", "", "{}"));
    assertThat(trigger("default", "m", "{\"question\":\"Weather?\"}", "got").payload().path("answer").asString())
        .isEqualTo("Rainy.");

    deploy(chat("default", agent("['closed']", "")));
    Message err = trigger("default", "m", "{\"question\":\"Weather?\"}", "err");
    assertThat(err.error().what()).isEqualTo("A picked Agent Tool (closed) is not deployed, or not open to this namespace");
  }

  @Test
  void aToolResultReachedFromNoAgentGoesOnByNobodyWaiting() throws Exception {
    deploy(new Flow(
        "f-x", "default", "no agent", "",
        List.of(node("m", "t-manual", "{}"), node("r", "tool-result", "{}"),
            node("ok", "t-collect", "{}"), node("late", "t-collect", "{}")),
        List.of(wire("m", "out", "r"), wire("r", "answered", "ok"), wire("r", "nobody-waiting", "late")),
        List.of()));
    assertThat(trigger("default", "m", "{\"a\":1}", "late").payload().path("a").asInt()).isEqualTo(1);
    assertThat(seen("ok")).isEmpty();
  }

  @Test
  void aLongResultIsCutOnACharacterAndTheModelIsToldSo() {
    String cut = ResultText.of("ä".repeat(1000), 1024).told();
    assertThat(cut).startsWith("ä".repeat(512)).doesNotStartWith("ä".repeat(513));
    assertThat(cut).endsWith("\n(cut at 1.0 KB of 2.0 KB)");
    // JSON is written only up to the limit, whole characters, the rest counted
    ResultText.Cut j = ResultText.of(JSON.readTree("{\"a\":\"" + "😀".repeat(400) + "\"}"), true, 1024);
    assertThat(j.cut()).isTrue();
    assertThat(j.totalBytes()).isEqualTo(8 + 1600);
    assertThat(ResultText.utf8(j.text())).isLessThanOrEqualTo(1024);
    assertThat(j.text()).startsWith("{\"a\":\"😀").doesNotContain("\uFFFD");
    assertThat(ResultText.of("short", 1024).told()).isEqualTo("short");
  }

  @Test
  void anAgentRunsSixteenRunsAtOnceUnlessItsWorkersAreSet() throws Exception {
    // every run's tool waits at the gate, so the runs going at once are the ones whose tool started
    // per run: a tool call first, the answer once the request carries the tool's result
    fake.on(
        "POST",
        "/v1/chat/completions",
        r -> Answer.json((r.text().contains("\"role\":\"tool\"")
                ? answer("Rainy.") : calls("c1", "get_weather", "{'city':'Hamburg'}")).replace('\'', '"')));
    deploy(
        chat("default", agent("['tw']", ",'timeLimitSeconds':60")),
        weatherTool("default", "tw", "get_weather", ",'timeLimitSeconds':30", "{'hold':true}"));
    for (int i = 0; i < 18; i++) {
      engine.operate().trigger("default", "m", JSON.readTree("{\"question\":\"q\"}"), null, null);
    }
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (seen("tw-w").size() < 16 && System.nanoTime() < until) {
      Thread.sleep(50);
    }
    Thread.sleep(500);
    assertThat(seen("tw-w")).hasSize(16);
    GATE.release(18);
    for (int i = 0; i < 18; i++) {
      assertThat(seen("got").poll(20, TimeUnit.SECONDS)).as("answer %d", i).isNotNull();
    }
  }
}
