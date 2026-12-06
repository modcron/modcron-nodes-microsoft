// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A fake Microsoft Graph on a local port. Routes are tried in the order they were added. */
final class FakeGraph implements AutoCloseable {
  static final JsonMapper J = JsonMapper.builder().build();

  /** What the fake saw. */
  record Seen(
      String method, String path, String query, Map<String, String> headers, byte[] bodyBytes) {
    JsonNode body() {
      return bodyBytes.length == 0 ? null : J.readTree(bodyBytes);
    }

    /** The query as decoded name/value pairs. */
    Map<String, String> params() {
      Map<String, String> m = new LinkedHashMap<>();
      if (query != null) {
        for (String p : query.split("&")) {
          String[] kv = p.split("=", 2);
          m.put(
              java.net.URLDecoder.decode(kv[0], StandardCharsets.UTF_8),
              kv.length > 1 ? java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
        }
      }
      return m;
    }
  }

  /** What to answer. */
  record Reply(int status, byte[] body, Map<String, String> headers) {
    static Reply json(int status, String json) {
      return new Reply(
          status,
          json.getBytes(StandardCharsets.UTF_8),
          Map.of("Content-Type", "application/json"));
    }

    static Reply ok(String json) {
      return json(200, json);
    }

    static Reply empty(int status) {
      return new Reply(status, new byte[0], Map.of());
    }

    static Reply error(int status, String code, String message) {
      return json(
          status, "{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}}");
    }
  }

  private record Route(String method, Pattern path, Function<Seen, Reply> handler) {}

  volatile HttpServer server;
  final List<Seen> seen = new CopyOnWriteArrayList<>();

  /**
   * The id {@code GET /me?$select=id} answers when no route takes it: the account the fake is
   * signed in as. Those look-ups (the delta triggers' account check) go to {@link #accountLookups},
   * not {@link #seen}, so tests of other calls need not count them.
   */
  volatile String account = "account-a";

  /** The account look-ups answered by the fake itself, with the token each carried. */
  final List<Seen> accountLookups = new CopyOnWriteArrayList<>();

  /** The fake is now signed in as another account (a test also gives the host a new token). */
  void signInAs(String id) {
    account = id;
  }

  private final List<Route> routes = new ArrayList<>();

  FakeGraph() throws IOException {
    server = listen(0);
  }

  /** Stops listening on the port, so a connection to it is refused, until {@link #up}. */
  void down() {
    server.stop(0);
  }

  /** Listens again on the same port. */
  void up() throws IOException {
    server = listen(server.getAddress().getPort());
  }

  private HttpServer listen(int port) throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
    server.createContext(
        "/",
        ex -> {
          Map<String, String> headers = new LinkedHashMap<>();
          ex.getRequestHeaders()
              .forEach((k, v) -> headers.put(k.toLowerCase(), String.join(",", v)));
          Seen s =
              new Seen(
                  ex.getRequestMethod(),
                  ex.getRequestURI().getRawPath(),
                  ex.getRequestURI().getRawQuery(),
                  headers,
                  ex.getRequestBody().readAllBytes());
          Reply r = null;
          synchronized (routes) {
            for (Route route : routes) {
              if (route.method().equals(s.method()) && route.path().matcher(s.path()).matches()) {
                seen.add(s);
                r = route.handler().apply(s);
                break;
              }
            }
          }
          if (r == null
              && s.method().equals("GET")
              && s.path().equals("/v1.0/me")
              && "id".equals(s.params().get("$select"))) {
            accountLookups.add(s);
            r = Reply.ok("{\"id\":" + J.writeValueAsString(account) + "}");
          } else if (r == null) {
            seen.add(s);
            r = Reply.error(404, "NotFound", "No route for " + s.method() + " " + s.path());
          }
          r.headers().forEach((k, v) -> ex.getResponseHeaders().add(k, v));
          ex.sendResponseHeaders(r.status(), r.body().length == 0 ? -1 : r.body().length);
          if (r.body().length > 0) {
            ex.getResponseBody().write(r.body());
          }
          ex.close();
        });
    server.start();
    return server;
  }

  String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1.0";
  }

  /** Answers requests whose method matches and whose path matches the regex (path after /v1.0). */
  FakeGraph on(String method, String pathRegex, Function<Seen, Reply> handler) {
    synchronized (routes) {
      routes.add(new Route(method, Pattern.compile("/v1\\.0" + pathRegex), handler));
    }
    return this;
  }

  /** Like {@link #on} for a path that is not under /v1.0, such as an upload address. */
  FakeGraph onAbsolute(String method, String pathRegex, Function<Seen, Reply> handler) {
    synchronized (routes) {
      routes.add(new Route(method, Pattern.compile(pathRegex), handler));
    }
    return this;
  }

  FakeGraph on(String method, String pathRegex, Reply reply) {
    return on(method, pathRegex, s -> reply);
  }

  /** The requests seen so far for a method and path regex. */
  List<Seen> requests(String method, String pathRegex) {
    Pattern p = Pattern.compile("/v1\\.0" + pathRegex);
    return seen.stream()
        .filter(s -> s.method().equals(method) && p.matcher(s.path()).matches())
        .toList();
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
