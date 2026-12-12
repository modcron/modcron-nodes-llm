// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.node.HeldCaller;
import com.modcron.node.Member;
import com.modcron.node.Members;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Agent's tools on a server with Node API 0.10: the Agent Tools picked, found with {@code
 * NodeHost.callables}, and each call handed to its tool's flow with {@code Member.call}, answered
 * by a Tool Result ({@code NodeHost.answerCall}) or a reply connector.
 */
final class ToolCalls implements Agent.Toolbox {

  /** The Agent Tool node type. */
  static final String TYPE = "agent-tool";

  /**
   * The most kept of an answer: Tool Result's largest setting (1,024 KB) and room for its cut note,
   * so a Tool Result's answer, cut already at its own setting, is never cut again; an answer by a
   * reply connector is cut here. Made only up to this, never as a copy of a whole payload.
   */
  static final long MOST_BYTES = 1025 * 1024;

  static final String NEEDS_010 = "Agent Tools need a Modcron server with Node API 0.10 or later";

  /** What a call's answer says to the model. */
  record Answer(String text, boolean error) {}

  /** A message that reached the caller, as the model reads it. */
  static Answer answer(Message m) {
    // made only up to MOST_BYTES, never as a copy of a whole large payload
    String text = ResultText.of(m.payload(), false, MOST_BYTES).told();
    boolean error = m.error() != null;
    if (error && text.isEmpty()) {
      text = ResultText.of(m.error().what(), MOST_BYTES).told();
    }
    return new Answer(text, error);
  }

  static String noResultWords(String tool, Duration limit) {
    return tool + " gave no result within " + AgentLoop.words(limit);
  }

  @Override
  public List<ToolTalk.Tool> tools(NodeHost<Agent.Config> host, List<String> ids) throws NodeError {
    if (ids.isEmpty()) {
      return List.of();
    }
    Map<String, Member> byId = byId(host);
    List<ToolTalk.Tool> tools = new ArrayList<>();
    Map<String, String> names = new HashMap<>();
    for (String id : ids) {
      Member m = byId.get(id);
      if (m == null) {
        throw new NodeError("A picked Agent Tool (" + id + ") is not deployed, or not open to this namespace");
      }
      String name = m.shown().path("name").asString("");
      String before = names.put(name, m.name());
      if (before != null) {
        throw new NodeError("Two picked Agent Tools are called '" + name + "': tool names must differ");
      }
      tools.add(new ToolTalk.Tool(name, m.shown().path("description").asString(""), (ObjectNode) m.shown().path("schema")));
    }
    return tools;
  }

  private static Map<String, Member> byId(NodeHost<?> host) throws NodeError {
    Members members;
    try {
      members = host.callables(TYPE);
    } catch (UnsupportedOperationException old) {
      throw new NodeError(NEEDS_010);
    }
    Map<String, Member> byId = new LinkedHashMap<>();
    for (Member m : members.all()) {
      byId.put(m.nodeId(), m);
    }
    return byId;
  }

  @Override
  public AgentLoop.Tools runner(NodeHost<Agent.Config> host, Message in) {
    Held held = new Held(host.memory());
    return new AgentLoop.Tools() {
      @Override
      public List<ToolTalk.Outcome> run(List<ToolTalk.Use> uses, Duration left) throws NodeError {
        return ToolCalls.run(host, in, uses, left, held);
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
  }

  /**
   * The working memory of a round's results, held from the moment each arrives until the
   * conversation counts them: a round may bring 16 results of up to 1 MB each.
   *
   * <p>A hold is taken on the thread that answers the call (the tool flow's Tool Result, or the
   * engine's for a time-out), through the Agent's own {@code host.memory()}, and given back on the
   * Agent's worker ({@link #release}, {@link #close}). A lease is not tied to the thread that took
   * it: {@code MemoryLease.close} may be called from any thread.
   *
   * <p>Once the run has ended ({@link #close}) nothing more is held: a call still out whose
   * answer comes later is read by nobody, so it takes no memory.
   */
  static final class Held {
    private final com.modcron.node.NodeMemory memory;
    private final List<com.modcron.node.MemoryLease> leases = new ArrayList<>();
    private boolean closed;

    Held(com.modcron.node.NodeMemory memory) {
      this.memory = memory;
    }

    /**
     * Holds a result's text; false when there is no room now (never waits: the caller answers
     * fast). After the run has ended: true, and nothing held.
     */
    synchronized boolean hold(String text) {
      if (closed) {
        return true;
      }
      try {
        leases.add(memory.reserve(com.modcron.node.MemoryEstimate.text(text.length())));
        return true;
      } catch (com.modcron.node.Overloaded o) {
        return false;
      }
    }

    synchronized void release() {
      leases.forEach(com.modcron.node.MemoryLease::close);
      leases.clear();
    }

    /** The run has ended: everything let go, and nothing held from now on. */
    synchronized void close() {
      closed = true;
      release();
    }

    /** Bytes held now (tests). */
    synchronized long bytes() {
      long n = 0;
      for (com.modcron.node.MemoryLease l : leases) {
        n += l.bytes();
      }
      return n;
    }
  }

  static String noRoomWords(String tool, int chars) {
    return tool + "'s result (" + ResultText.size(chars) + ") could not be taken: there is no room in this"
        + " server's working memory now. It was carried out; ask for less, or for a part of it.";
  }

  /** One round's calls: all handed over at once, then waited for within the time left. */
  private static List<ToolTalk.Outcome> run(
      NodeHost<Agent.Config> host, Message in, List<ToolTalk.Use> uses, Duration left, Held held)
      throws NodeError {
    Map<String, Member> byName = new HashMap<>();
    Map<String, Member> picked = byId(host);
    for (String id : host.config().toolIds()) {
      Member m = picked.get(id);
      if (m != null) {
        byName.put(m.shown().path("name").asString(""), m);
      }
    }
    long t0 = System.nanoTime();
    List<ToolTalk.Outcome> done = new ArrayList<>();
    Map<ToolTalk.Use, CompletableFuture<ToolTalk.Outcome>> out = new LinkedHashMap<>();
    Map<ToolTalk.Use, Duration> limits = new HashMap<>();
    for (ToolTalk.Use u : uses) {
      Member m = byName.get(u.name());
      if (m == null) {
        done.add(new ToolTalk.Outcome(u, "Not called: the tool " + u.name() + " is no longer deployed", true));
        continue;
      }
      Duration own = Duration.ofSeconds(Math.max(1, m.shown().path("timeLimitSeconds").asLong(60)));
      Duration limit = own.compareTo(left) < 0 ? own : left;
      if (limit.toMillis() < 1) {
        done.add(new ToolTalk.Outcome(u, "Not called: the run's time limit is reached", true));
        continue;
      }
      CompletableFuture<ToolTalk.Outcome> f = new CompletableFuture<>();
      try {
        m.call(in.withPayload(u.arguments()), limit, new Caller(u, limit, f, held));
      } catch (NodeError refused) {
        // refused before its flow ran (disabled, arguments, hop limit): nothing was carried out
        done.add(new ToolTalk.Outcome(u, refused.getMessage(), true));
        continue;
      } catch (RuntimeException e) {
        done.add(new ToolTalk.Outcome(u, u.name() + " may have been carried out; its result was lost", true));
        continue;
      }
      out.put(u, f);
      limits.put(u, limit);
    }
    for (Map.Entry<ToolTalk.Use, CompletableFuture<ToolTalk.Outcome>> e : out.entrySet()) {
      // the engine answers each at its deadline (timedOut); a little more lets that answer arrive
      long waitNs = limits.get(e.getKey()).toNanos() + TimeUnit.SECONDS.toNanos(2) - (System.nanoTime() - t0);
      ToolTalk.Use u = e.getKey();
      try {
        done.add(await(host, e.getValue(), Math.max(TimeUnit.MILLISECONDS.toNanos(1), waitNs)));
      } catch (TimeoutException t) {
        // the engine's own words when its wait ended it (NoAnswer: in a simulation "no answer is
        // waited for in a test run"), whatever they are; else ours
        done.add(new ToolTalk.Outcome(
            u, t.getMessage() != null ? u.name() + ": " + t.getMessage() : noResultWords(u.name(), limits.get(u)), true));
      }
    }
    return done;
  }

  /**
   * The wait for a call's answer: the engine's own ({@code NodeHost.await}, Node API 0.10). Its
   * clock for the time limit per message is stopped while it waits (the run's own Time limit
   * still counts), and a reset, deploy or stop ends it with {@code WaitCancelled}, which is let go
   * by: the run's mark stays, so the message, taken again, is refused in words, never run again.
   * A host without it (a test harness) waits plainly.
   */
  private static ToolTalk.Outcome await(NodeHost<?> host, CompletableFuture<ToolTalk.Outcome> f, long nanos)
      throws TimeoutException, NodeError {
    try {
      return host.await(f, Duration.ofNanos(nanos));
    } catch (com.modcron.node.NoAnswer late) {
      throw new TimeoutException(late.getMessage());
    } catch (UnsupportedOperationException noEngineWait) {
      try {
        return f.get(nanos, TimeUnit.NANOSECONDS);
      } catch (InterruptedException i) {
        Thread.currentThread().interrupt();
        throw new NodeError("The agent was stopped while waiting for its tools", i);
      } catch (ExecutionException x) {
        throw new NodeError(String.valueOf(x.getCause()), x.getCause());
      }
    }
  }

  /** One call's caller: answered exactly once by the engine. */
  private record Caller(ToolTalk.Use use, Duration limit, CompletableFuture<ToolTalk.Outcome> f, Held held)
      implements HeldCaller {
    @Override
    public Answered answer(Message reply) {
      Answer a = ToolCalls.answer(reply);
      if (!held.hold(a.text())) {
        f.complete(new ToolTalk.Outcome(use, noRoomWords(use.name(), a.text().length()), true));
        return new Answered(507, 0);
      }
      f.complete(new ToolTalk.Outcome(use, a.text(), a.error()));
      return new Answered(a.error() ? 500 : 200, a.text().length());
    }

    @Override
    public Answered timedOut() {
      f.complete(new ToolTalk.Outcome(use, noResultWords(use.name(), limit), true));
      return new Answered(504, 0);
    }

    @Override
    public Answered gone(String why) {
      f.complete(new ToolTalk.Outcome(use, use.name() + " could not finish (" + why + "); it may have been partly carried out", true));
      return new Answered(503, 0);
    }
  }
}
