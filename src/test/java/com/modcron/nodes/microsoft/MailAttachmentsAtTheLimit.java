// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.kit.testing.SmallServer;
import com.modcron.testing.ServerJvm;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;

/**
 * A limit test's work, run by {@link LimitTest} in a JVM of its own: Microsoft Mail's
 * get-attachment of every attachment of a mail, each node at once, in a real engine with working
 * memory sized as a server sizes it. The stand-in Graph lists {@code count} attachments of {@code
 * mib} MB each (Graph gives each in a JSON answer of at most 10 MB, its bytes as base64 text, so 7
 * MB is near the most one can be) and writes each answer a chunk at a time, never held whole (it
 * shares the heap); the first attachment of each node is held until all nodes have asked, so they
 * are read at once.
 *
 * <p>Arguments: {@code <nodes, comma-separated> <count> <mib> <expect: file|words|words:<what they
 * say>|either>}. Prints what arrived; exits 0 when every node ended in all of its attachments
 * whole or a refusal in words, as expected; 1 otherwise. Running out of memory ends the JVM.
 */
public final class MailAttachmentsAtTheLimit {
  private MailAttachmentsAtTheLimit() {}

  static void json(HttpExchange ex, String body) throws IOException {
    byte[] b = body.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().add("Content-Type", "application/json");
    ex.sendResponseHeaders(200, b.length);
    ex.getResponseBody().write(b);
    ex.close();
  }

  /** Graph's answer for a file attachment of {@code size} zero bytes, written as it goes. */
  static void attachment(HttpExchange ex, String id, long size) throws IOException {
    byte[] head =
        ("{\"@odata.type\":\"#microsoft.graph.fileAttachment\",\"id\":\"" + id + "\",\"name\":\""
                + id + ".bin\",\"contentType\":\"application/octet-stream\",\"size\":" + size
                + ",\"isInline\":false,\"contentBytes\":\"")
            .getBytes(StandardCharsets.US_ASCII);
    byte[] tail = "\"}".getBytes(StandardCharsets.US_ASCII);
    long groups = size / 3;
    int rest = (int) (size % 3);
    long text = groups * 4 + (rest == 0 ? 0 : 4);
    ex.getResponseHeaders().add("Content-Type", "application/json");
    ex.sendResponseHeaders(200, head.length + text + tail.length);
    byte[] chunk = "AAAA".repeat(16 * 1024).getBytes(StandardCharsets.US_ASCII);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(head);
      for (long sent = 0; sent < groups * 4; sent += chunk.length) {
        out.write(chunk, 0, (int) Math.min(chunk.length, groups * 4 - sent));
      }
      if (rest == 1) {
        out.write("AA==".getBytes(StandardCharsets.US_ASCII));
      } else if (rest == 2) {
        out.write("AAA=".getBytes(StandardCharsets.US_ASCII));
      }
      out.write(tail);
    }
  }

  public static void main(String[] args) throws Exception {
    ServerJvm.requireImageCollector();
    List<String> nodes = List.of(args[0].split(","));
    int count = Integer.parseInt(args[1]);
    long size = Long.parseLong(args[2]) << 20;
    String expect = args[3];
    System.out.println(
        "Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB; " + nodes.size() + " x a mail"
            + " of " + count + " attachments of " + size + " bytes");
    CountDownLatch all = new CountDownLatch(nodes.size());
    HttpServer graph = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    graph.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    graph.createContext(
        "/",
        ex -> {
          ex.getRequestBody().readAllBytes();
          String path = ex.getRequestURI().getPath();
          if (!"Bearer demo-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
            ex.sendResponseHeaders(401, -1);
            ex.close();
            return;
          }
          if (path.endsWith("/attachments")) {
            StringBuilder list = new StringBuilder();
            for (int i = 0; i < count; i++) {
              list.append(i == 0 ? "" : ",")
                  .append("{\"id\":\"att-").append(i).append("\",\"size\":").append(size)
                  .append("}");
            }
            json(ex, "{\"value\":[" + list + "]}");
            return;
          }
          String id = path.substring(path.lastIndexOf('/') + 1);
          if (id.equals("att-0")) {
            all.countDown(); // the first attachment of each node: every node reads at once
            try {
              all.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          attachment(ex, id, size);
        });
    graph.start();
    GraphClients.base = "http://127.0.0.1:" + graph.getAddress().getPort() + "/v1.0";
    boolean ok;
    try (SmallServer server =
        SmallServer.start(
            MsMail.class,
            Microsoft365.class,
            DownloadsAtTheLimit.Once.class,
            DownloadsAtTheLimit.Words.class)) {
      System.out.println("Working memory: " + (server.workBytes() >> 20) + " MB");
      server.service("ms", new Microsoft365("common", "client-id", null, null));
      server.accessToken("ms", "demo-token");
      server.node("words", "ms-limit-words", Map.of());
      server.toSink("words", "out");
      for (String n : nodes) {
        server.node(
            n,
            "ms-mail",
            Map.of("service", "ms", "operation", "get-attachment", "messageId", "mail-" + n));
        server.node("once-" + n, "ms-limit-once", Map.of());
        server.wire("once-" + n, "out", n).toSink(n, "out");
        server.wire(n, "error", "words");
      }
      server.deploy();
      boolean arrived = server.awaitArrived(nodes.size(), Duration.ofSeconds(180));
      int results = 0;
      int words = 0;
      for (SmallServer.Arrived a : server.arrived()) {
        JsonNode p = a.payload();
        if (p.has("refused")) {
          System.out.println("Refused in words: " + p.path("refused").asString());
          words++;
        } else {
          long total = a.attachments().values().stream().mapToLong(Long::longValue).sum();
          System.out.println("A result: " + a.attachments().size() + " attachments, " + total
              + " bytes");
          if (a.attachments().size() == count && total == count * size) {
            results++;
          } else {
            System.out.println("... not the whole of what was sent");
          }
        }
      }
      ok = arrived && results + words == nodes.size();
      if (expect.equals("file")) {
        ok &= results == nodes.size();
      } else if (expect.startsWith("words")) {
        ok &= words == nodes.size();
        String must = expect.startsWith("words:") ? expect.substring(6) : "";
        for (SmallServer.Arrived a : server.arrived()) {
          ok &= a.payload().path("refused").asString("").contains(must);
        }
      }
      System.out.println(
          (ok ? "OK" : "NOT OK") + ": " + results + " whole, " + words + " in words, of "
              + nodes.size() + (arrived ? "" : " (not all arrived in time)"));
    } finally {
      graph.stop(0);
    }
    System.exit(ok ? 0 : 1);
  }
}
