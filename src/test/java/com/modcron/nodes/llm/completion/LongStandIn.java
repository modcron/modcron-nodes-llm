// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A stand-in provider on 127.0.0.1 whose answer is a long stream of server-sent events, made as it
 * is sent (never held): {@code events} events from {@code event(i)}, then {@code end}. It notes the
 * bytes sent and whether the client went away before the end.
 */
public final class LongStandIn implements AutoCloseable {
  /** The i-th event's text, written as it is sent. */
  public interface Events {
    String event(long i);
  }

  private final HttpServer server;
  public final AtomicLong sent = new AtomicLong();
  public volatile boolean cut;
  public volatile boolean finished;

  public LongStandIn(String path, long events, Events each, String end) throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext(
        path,
        ex -> {
          ex.getRequestBody().readAllBytes();
          ex.getResponseHeaders().add("Content-Type", "text/event-stream");
          ex.sendResponseHeaders(200, 0);
          try (OutputStream out = ex.getResponseBody()) {
            for (long i = 0; i < events; i++) {
              byte[] b = each.event(i).getBytes(StandardCharsets.UTF_8);
              out.write(b);
              sent.addAndGet(b.length);
            }
            byte[] e = end.getBytes(StandardCharsets.UTF_8);
            out.write(e);
            sent.addAndGet(e.length);
            finished = true;
          } catch (IOException gone) {
            cut = true; // the client went away
          }
        });
    server.start();
  }

  /** The base URL, with {@code suffix} (such as /v1). */
  public String base(String suffix) {
    return "http://127.0.0.1:" + server.getAddress().getPort() + suffix;
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
