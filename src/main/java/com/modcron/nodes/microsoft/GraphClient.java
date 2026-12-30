// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.NodeError;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Calls Microsoft Graph over REST with the JDK HTTP client. It signs each call with a token from
 * the {@link TokenSource}, repeats a call that was throttled (429) or, if it is safe to repeat,
 * briefly unavailable (502, 503, 504) after the time Graph asks for (see {@link #retryable}),
 * follows paging, and turns Graph's error answers into {@link GraphException}.
 *
 * <p>A 401 (Graph refused the token, so nothing was done) is tried once more with the token asked
 * for again ({@link TokenSource#invalidate}). A 403 is not repeated: a token does not give the
 * account a right or permission it lacks, and a send must not go out twice. The one exception is a
 * trigger's poll token, for which a 403 may mean the service is now signed in as another account
 * ({@link TokenSource#mayRenewForAccessDenied}); it gets the same one more try.
 */
final class GraphClient {
  static final String DEFAULT_BASE = "https://graph.microsoft.com/v1.0";
  static final JsonMapper JSON = Json.MAPPER;

  /** The most bytes of a JSON answer that are read. */
  static final long MAX_ANSWER_BYTES = 10L * 1024 * 1024;

  /** The most bytes of a file that are read. */
  static final long MAX_DOWNLOAD_BYTES = 50L * 1024 * 1024;

  /** The most seconds one wait for a throttled call may take. */
  static final int MAX_WAIT_SECONDS = 60;

  /**
   * How the client waits between tries. It must be one that can be ended: {@code host.sleep} in a
   * processing node, a wait that the trigger's stop ends in a trigger (see {@link GraphClients}).
   */
  interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }

  /** A raw answer. */
  record Raw(int status, Map<String, String> headers, byte[] body) {
    JsonNode json() {
      if (body.length == 0) {
        return JSON.createObjectNode();
      }
      return JSON.readTree(body);
    }

    /** The answer's JSON; one that cannot be read (not JSON, or nested too deep) is a NodeError. */
    JsonNode answer() throws NodeError {
      try {
        return json();
      } catch (RuntimeException e) {
        if (Json.isTooDeep(e)) {
          throw new NodeError("Graph's answer is " + Json.TOO_DEEP_TEXT, e);
        }
        throw new NotJson(e);
      }
    }
  }

  /**
   * A success answer that is not JSON at all: usually not Graph's, but a captive portal's or a
   * proxy's page in its place. Pollers take it as "not now".
   */
  static final class NotJson extends NodeError {
    private static final long serialVersionUID = 1L;

    NotJson(Throwable cause) {
      super("Graph's answer is not JSON", cause);
    }
  }

  /** No answer, or one cut off on its way: the call may or may not have arrived. */
  static final class Unreachable extends NodeError {
    private static final long serialVersionUID = 1L;

    Unreachable(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * Where the client says how the service as a whole is doing (see {@link #status}): only what
   * concerns the service itself, never one call's failure, and never a word of a secret.
   */
  interface ServiceStatus {
    ServiceStatus NONE =
        new ServiceStatus() {
          @Override
          public void error(String words) {}

          @Override
          public void ok() {}
        };

    /** The service does not work: its sign-in is refused, or Microsoft cannot be reached. */
    void error(String words);

    /** Microsoft took the sign-in and answered: the service works. */
    void ok();
  }

  static final String SIGN_IN_NEEDED =
      "Microsoft needs this service signed in again: it has no valid sign-in. Use Sign in on the"
          + " service.";
  static final String SIGN_IN_REFUSED =
      "Microsoft refused this service's sign-in (401), also after asking for a new one. Sign in"
          + " again.";
  static final String RENEWAL_UNREACHABLE =
      "The sign-in could not be renewed: Microsoft's sign-in address could not be reached.";
  static final String GRAPH_UNREACHABLE =
      "Microsoft Graph could not be reached from this server.";
  static final String GRAPH_CERTIFICATE =
      "An encrypted connection to Microsoft Graph could not be set up (its certificate may not be"
          + " trusted by this server).";

  private volatile ServiceStatus status = ServiceStatus.NONE;

  private volatile boolean leaveLongWaits;

  /**
   * For a trigger, which keeps its own time: a Retry-After longer than one wait here ends the call
   * at once instead of being retried sooner than asked. Returns this client.
   */
  GraphClient leavingLongWaits() {
    leaveLongWaits = true;
    return this;
  }

  /** Says the service's state to {@code to} from now on; returns this client. */
  GraphClient reportingTo(ServiceStatus to) {
    this.status = to == null ? ServiceStatus.NONE : to;
    return this;
  }

  private final HttpClient http;

  private final String base;
  private final TokenSource tokens;
  private final Duration timeout;
  private final int maxTries;
  private final Sleeper sleeper;
  private final java.util.function.Consumer<String> waitLog;

  /** {@code waitLog} gets one line (for the node log) at each wait for a throttled call. */
  GraphClient(
      HttpClient http,
      String base,
      TokenSource tokens,
      Duration timeout,
      int maxTries,
      Sleeper sleeper,
      java.util.function.Consumer<String> waitLog) {
    this.http = http;
    this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    this.tokens = tokens;
    this.timeout = timeout;
    this.maxTries = maxTries;
    this.sleeper = sleeper;
    this.waitLog = waitLog;
  }

  // ---------------------------------------------------------------- simple calls

  JsonNode get(String path, Map<String, String> query) throws GraphException, NodeError {
    return call("GET", path, query, null, null);
  }

  JsonNode post(String path, JsonNode body) throws GraphException, NodeError {
    return call("POST", path, null, null, body);
  }

  /**
   * A POST whose answer's status the caller reports (a send: Graph answers 202 Accepted with no
   * body). A success answer that is not JSON is still an error, as for {@link #post}.
   */
  Raw postForStatus(String path, JsonNode body) throws GraphException, NodeError {
    byte[] bytes = body == null ? null : JSON.writeValueAsBytes(body);
    Raw r = raw("POST", path, null, null, bytes, body == null ? null : "application/json");
    r.answer();
    return r;
  }

  JsonNode patch(String path, JsonNode body) throws GraphException, NodeError {
    return call("PATCH", path, null, null, body);
  }

  JsonNode delete(String path) throws GraphException, NodeError {
    return call("DELETE", path, null, null, null);
  }

  /** Any call with a JSON body; the answer's JSON, or an empty object when there is none. */
  JsonNode call(
      String method,
      String pathOrUrl,
      Map<String, String> query,
      Map<String, String> headers,
      JsonNode body)
      throws GraphException, NodeError {
    byte[] bytes = body == null ? null : JSON.writeValueAsBytes(body);
    Raw raw =
        raw(method, pathOrUrl, query, headers, bytes, body == null ? null : "application/json");
    return raw.answer();
  }

  // ---------------------------------------------------------------- paging

  /** The items of a collection, following {@code @odata.nextLink}, up to {@code max} items. */
  List<JsonNode> list(String path, Map<String, String> query, int max)
      throws GraphException, NodeError {
    return list(path, query, null, max);
  }

  List<JsonNode> list(String path, Map<String, String> query, Map<String, String> headers, int max)
      throws GraphException, NodeError {
    List<JsonNode> items = new ArrayList<>();
    String next = path;
    Map<String, String> q = query;
    while (next != null && items.size() < max) {
      JsonNode page = call("GET", next, q, headers, null);
      JsonNode value = page.path("value");
      if (value.isArray()) {
        for (JsonNode v : value) {
          if (items.size() >= max) {
            break;
          }
          items.add(v);
        }
      }
      JsonNode link = page.path("@odata.nextLink");
      next = link.isString() ? link.asString() : null;
      q = null; // the next link carries its own query
    }
    return items;
  }

  // ---------------------------------------------------------------- bytes

  /**
   * Downloads content; follows the redirect Graph gives to the storage address without the token.
   */
  byte[] download(String path) throws GraphException, NodeError {
    Raw r = raw("GET", path, null, null, null, null, MAX_DOWNLOAD_BYTES);
    return r.body();
  }

  /**
   * As above, the file read under working memory into {@code into} (see {@link Downloads}): it is
   * held there until {@link Downloads#attach} puts it on the message.
   */
  byte[] download(String path, Downloads into) throws GraphException, NodeError {
    return raw("GET", path, null, null, null, null, MAX_DOWNLOAD_BYTES, false, into.reader(timeout))
        .body();
  }

  /**
   * How the body of a successful answer is read, when not as it is up to the call's limit: into
   * working memory reserved for it first (see {@link Downloads}).
   */
  interface BodyReader {
    /** Reads the body of {@code length} bytes (-1: not said), at most {@code max}. */
    byte[] read(InputStream in, long length, long max) throws IOException, NodeError;
  }

  /** The time limit of one try; also how long a read waits for working memory. */
  Duration timeout() {
    return timeout;
  }

  /**
   * A GET whose JSON answer (at most {@link #MAX_ANSWER_BYTES}) is read by {@code reader}, never
   * held as a tree: what the reader keeps of it is the result.
   */
  byte[] read(String path, Map<String, String> query, BodyReader reader)
      throws GraphException, NodeError {
    return raw("GET", path, query, null, null, null, MAX_ANSWER_BYTES, false, reader).body();
  }

  // ---------------------------------------------------------------- the one call

  /**
   * One call, with throttling handled. A 3xx answer to a GET is followed once to the address it
   * names, without the token (that is how Graph hands out file content).
   */
  Raw raw(
      String method,
      String pathOrUrl,
      Map<String, String> query,
      Map<String, String> headers,
      byte[] body,
      String contentType)
      throws GraphException, NodeError {
    return raw(method, pathOrUrl, query, headers, body, contentType, MAX_ANSWER_BYTES);
  }

  /** As above, with the most bytes of answer that will be read. */
  Raw raw(
      String method,
      String pathOrUrl,
      Map<String, String> query,
      Map<String, String> headers,
      byte[] body,
      String contentType,
      long limit)
      throws GraphException, NodeError {
    return raw(method, pathOrUrl, query, headers, body, contentType, limit, false, null);
  }

  /**
   * A page of a list (a delta page) that is too large to read, asked for again and read as a
   * stream: of each item only its {@code id} and the small fields of {@link #SKIM_KEEPS} (removal,
   * parent, file or folder) are kept, and of the page its {@code @odata.nextLink} and
   * {@code @odata.deltaLink}, so a page of one huge item can be moved past without holding it in
   * memory.
   */
  JsonNode skim(String pathOrUrl, Map<String, String> query, Map<String, String> headers)
      throws GraphException, NodeError {
    return raw("GET", pathOrUrl, query, headers, null, null, MAX_ANSWER_BYTES, true, null)
        .answer();
  }

  /** The small object fields of an item kept by {@link #skimBody}, besides its id. */
  static final java.util.Set<String> SKIM_KEEPS =
      java.util.Set.of("@removed", "parentReference", "folder", "file", "deleted");

  /** Reads a list answer as a stream, keeping only item ids and the page's links (see skim). */
  static byte[] skimBody(java.io.InputStream in) throws IOException {
    ObjectNode out = JSON.createObjectNode();
    tools.jackson.databind.node.ArrayNode items = out.putArray("value");
    try (in;
        tools.jackson.core.JsonParser p = JSON.createParser(in)) {
      if (p.nextToken() != tools.jackson.core.JsonToken.START_OBJECT) {
        throw new IOException("Graph's answer is not a JSON object");
      }
      while (p.nextToken() == tools.jackson.core.JsonToken.PROPERTY_NAME) {
        String field = p.currentName();
        tools.jackson.core.JsonToken t = p.nextToken();
        if (field.equals("value") && t == tools.jackson.core.JsonToken.START_ARRAY) {
          while (p.nextToken() == tools.jackson.core.JsonToken.START_OBJECT) {
            ObjectNode item = items.addObject();
            while (p.nextToken() == tools.jackson.core.JsonToken.PROPERTY_NAME) {
              String name = p.currentName();
              tools.jackson.core.JsonToken v = p.nextToken();
              if (name.equals("id") && v == tools.jackson.core.JsonToken.VALUE_STRING) {
                item.put("id", p.getString());
              } else if (SKIM_KEEPS.contains(name)
                  && v == tools.jackson.core.JsonToken.START_OBJECT) {
                // Small objects a trigger's judge needs (Files In: the parent and the kind).
                item.set(name, (JsonNode) p.readValueAsTree());
              } else {
                p.skipChildren(); // a large body or attachment is passed over, not read in
              }
            }
          }
        } else if ((field.equals("@odata.nextLink") || field.equals("@odata.deltaLink"))
            && t == tools.jackson.core.JsonToken.VALUE_STRING) {
          out.put(field, p.getString());
        } else {
          p.skipChildren();
        }
      }
    } catch (tools.jackson.core.JacksonException e) {
      throw new IOException("Graph's answer could not be read: " + e.getOriginalMessage(), e);
    }
    return JSON.writeValueAsBytes(out);
  }

  private Raw raw(
      String method,
      String pathOrUrl,
      Map<String, String> query,
      Map<String, String> headers,
      byte[] body,
      String contentType,
      long limit,
      boolean skim,
      BodyReader into)
      throws GraphException, NodeError {
    String url = url(pathOrUrl, query);
    checkAddress(url);
    boolean refreshed = false;
    boolean repeatedAfterGateway = false;
    for (int attempt = 1; ; attempt++) {
      HttpResponse<java.io.InputStream> response;
      byte[] data;
      try {
        HttpRequest.Builder b =
            HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer " + tokens.accessToken())
                .header("Accept", "application/json");
        if (headers != null) {
          headers.forEach(b::header);
        }
        if (contentType != null) {
          b.header("Content-Type", contentType);
        }
        b.method(
            method,
            body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body));
        response = BodyTime.send(http, b.build(), timeout); // the limit bounds the start only
        InputStream answer = BodyTime.idle(response.body(), timeout);
        boolean ok = response.statusCode() / 100 == 2;
        if (into != null && ok) {
          // A file: room for it is reserved before it is read, and it is read into that room.
          try (answer) {
            data = into.read(answer, contentLength(response), limit);
          }
        } else if (into != null) {
          // An error answer or the redirect to the file, never the file: read as JSON is.
          data = read(answer, MAX_ANSWER_BYTES);
        } else {
          data = skim && ok ? skimBody(answer) : read(answer, limit);
        }
      } catch (IllegalArgumentException e) {
        throw new NodeError("Invalid address " + url + ": " + Why.of(e), e);
      } catch (com.modcron.node.NeedsSigningIn e) {
        status.error(SIGN_IN_NEEDED);
        throw e;
      } catch (TokenUnavailable e) {
        status.error(RENEWAL_UNREACHABLE);
        throw e;
      } catch (java.net.http.HttpConnectTimeoutException e) {
        status.error(GRAPH_UNREACHABLE);
        throw new Unreachable("Graph could not be reached: " + Why.of(e), e);
      } catch (BodyTime.Stalled e) {
        throw new Unreachable(
            "Graph stopped sending the answer: " + e.getMessage() + mayHaveBeenCarriedOut(method), e);
      } catch (java.net.http.HttpTimeoutException e) {
        throw new Unreachable(
            "Graph did not answer within "
                + timeout.toSeconds()
                + " seconds"
                + mayHaveBeenCarriedOut(method),
            e);
      } catch (TooLarge e) {
        throw new AnswerTooLarge("The call to Graph failed: " + Why.of(e), e);
      } catch (java.net.ConnectException e) {
        // Refused, or the name did not resolve: nothing was sent.
        status.error(GRAPH_UNREACHABLE);
        throw new Unreachable("Graph could not be reached: " + Why.of(e), e);
      } catch (javax.net.ssl.SSLException e) {
        status.error(GRAPH_CERTIFICATE);
        throw new Unreachable(
            "The call to Graph failed: " + Why.of(e) + mayHaveBeenCarriedOut(method), e);
      } catch (IOException e) {
        throw new Unreachable(
            "The call to Graph failed: " + Why.of(e) + mayHaveBeenCarriedOut(method), e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new NodeError("The call to Graph was interrupted", e);
      }
      int status = response.statusCode();
      if (status < 500 && status != 401 && status != 429) {
        this.status.ok(); // Graph took the sign-in and answered (whatever it said of this call)
      }
      Map<String, String> h = new LinkedHashMap<>();
      response.headers().map().forEach((k, v) -> h.put(k.toLowerCase(), String.join(", ", v)));
      if (status >= 300 && status < 400 && method.equals("GET") && h.containsKey("location")) {
        return follow(h.get("location"), into);
      }
      if (status >= 200 && status < 300) {
        return new Raw(status, h, data);
      }
      if (alreadyDone(method, status, repeatedAfterGateway)) {
        return new Raw(204, h, new byte[0]);
      }
      if (!refreshed && (status == 401 || (status == 403 && tokens.mayRenewForAccessDenied()))) {
        // Graph refused the token (401; nothing was done): it may have just expired, or the
        // sign-in changed. Ask for a current one and try once more. A 403 only for a trigger's
        // poll token, whose current token may be another account's; never for a send.
        refreshed = true;
        tokens.invalidate();
        continue;
      }
      if (retryable(method, status)
          && attempt < maxTries
          && !(leaveLongWaits && asksForMore(h.get("retry-after")))) {
        repeatedAfterGateway |= status != 429;
        long wait = waitMillis(h.get("retry-after"), attempt);
        logWait(status, wait, attempt);
        try {
          sleeper.sleep(wait);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new NodeError("The call to Graph was interrupted", e);
        }
        continue;
      }
      if (status == 401) {
        this.status.error(SIGN_IN_REFUSED);
      }
      throw error(method, status, data, h);
    }
  }

  /**
   * Whether a call that got this status may be sent again. 429 means Graph refused the call, so any
   * method is repeated. 502, 503 and 504 usually come from a gateway that gave up waiting while the
   * call behind it may have gone through, so only calls that are safe to repeat (GET, HEAD, PUT,
   * DELETE, OPTIONS) are sent again; a POST or PATCH (a mail sent, a message posted, a row added)
   * is not, and its error says it may or may not have been carried out. The same holds for a
   * timeout or a dropped connection after sending. Graph takes no idempotency key ({@code
   * client-request-id} does not deduplicate), so there is no safe way to repeat such a call.
   */
  static boolean retryable(String method, int status) {
    if (status == 429) {
      return true;
    }
    return (status == 502 || status == 503 || status == 504) && idempotent(method);
  }

  /**
   * A DELETE that was sent again after a 502, 503 or 504 and now gets 404: the first one went
   * through behind the gateway, so the item is gone, as asked. Taken as done (an empty answer),
   * with a line in the node log, not as an error for a delete that was carried out. A 404 without
   * such a repeat (or after a 429, which refused the call) stays an error.
   */
  private boolean alreadyDone(String method, int status, boolean repeatedAfterGateway) {
    if (status != 404 || !repeatedAfterGateway || !"DELETE".equalsIgnoreCase(method)) {
      return false;
    }
    waitLog.accept(
        "Graph answered 404 to a DELETE sent again after a gateway error: the first one went"
            + " through, so it is taken as done");
    return true;
  }

  static boolean idempotent(String method) {
    return switch (method.toUpperCase(java.util.Locale.ROOT)) {
      case "GET", "HEAD", "PUT", "DELETE", "OPTIONS" -> true;
      default -> false;
    };
  }

  /**
   * For a call that is not safe to repeat and may have reached Graph: says so, for the error
   * output; empty for a safe call.
   */
  static String mayHaveBeenCarriedOut(String method) {
    return idempotent(method)
        ? ""
        : "; the request may or may not have been carried out (not repeated, as it is not safe to"
            + " repeat)";
  }

  /** Graph's error, with a note when a call that is not repeated may have gone through. */
  static GraphException error(String method, int status, byte[] body, Map<String, String> h) {
    GraphException e = error(status, body, h);
    if (status >= 500 && !idempotent(method)) {
      return new GraphException(
          status,
          e.code(),
          Why.of(e) + mayHaveBeenCarriedOut(method),
          e.requestId(),
          e.retryAfter());
    }
    return e;
  }

  /**
   * A call to an address that must not get the token, such as an upload session's address. Waits
   * and repeats like {@link #raw}, by the same {@link #retryable} rule.
   */
  Raw rawWithoutToken(String method, String url, Map<String, String> headers, byte[] body)
      throws GraphException, NodeError {
    boolean repeatedAfterGateway = false;
    for (int attempt = 1; ; attempt++) {
      HttpResponse<java.io.InputStream> response;
      byte[] data;
      try {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url));
        if (headers != null) {
          headers.forEach(b::header);
        }
        b.method(
            method,
            body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body));
        response = BodyTime.send(http, b.build(), timeout);
        data = read(BodyTime.idle(response.body(), timeout), MAX_DOWNLOAD_BYTES);
      } catch (IllegalArgumentException e) {
        throw new NodeError("Invalid address " + url + ": " + Why.of(e), e);
      } catch (IOException e) {
        throw new NodeError("The call to Graph failed: " + Why.of(e), e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new NodeError("The call to Graph was interrupted", e);
      }
      int status = response.statusCode();
      Map<String, String> h = new LinkedHashMap<>();
      response.headers().map().forEach((k, v) -> h.put(k.toLowerCase(), String.join(", ", v)));
      if (status >= 200 && status < 300) {
        return new Raw(status, h, data);
      }
      if (alreadyDone(method, status, repeatedAfterGateway)) {
        return new Raw(204, h, new byte[0]);
      }
      if (retryable(method, status) && attempt < maxTries) {
        repeatedAfterGateway |= status != 429;
        long wait = waitMillis(h.get("retry-after"), attempt);
        logWait(status, wait, attempt);
        try {
          sleeper.sleep(wait);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new NodeError("The call to Graph was interrupted", e);
        }
        continue;
      }
      throw error(method, status, data, h);
    }
  }

  private void logWait(int status, long millis, int attempt) {
    waitLog.accept(
        "Graph answered "
            + status
            + " (throttled or busy); waiting "
            + millis / 1000
            + " s, then trying again (try "
            + (attempt + 1)
            + " of "
            + maxTries
            + ")");
  }

  private Raw follow(String location, BodyReader into) throws GraphException, NodeError {
    try {
      HttpResponse<java.io.InputStream> r =
          BodyTime.send(http, HttpRequest.newBuilder(URI.create(location)).GET().build(), timeout);
      InputStream answer = BodyTime.idle(r.body(), timeout);
      byte[] data;
      if (into != null && r.statusCode() / 100 == 2) {
        // The file: room for it is reserved before it is read, and it is read into that room.
        try (answer) {
          data = into.read(answer, contentLength(r), MAX_DOWNLOAD_BYTES);
        }
      } else {
        data = read(answer, into != null ? MAX_ANSWER_BYTES : MAX_DOWNLOAD_BYTES);
      }
      if (r.statusCode() < 200 || r.statusCode() >= 300) {
        throw error(r.statusCode(), data, Map.of());
      }
      return new Raw(r.statusCode(), Map.of(), data);
    } catch (IOException e) {
      throw new NodeError("The download failed: " + Why.of(e), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new NodeError("The download was interrupted", e);
    }
  }

  /**
   * Reads an answer, at most {@code limit} bytes; a longer one is an error, not an out-of-memory.
   */
  static byte[] read(java.io.InputStream in, long limit) throws IOException {
    try (in) {
      byte[] data = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, limit + 1));
      if (data.length > limit) {
        throw new TooLarge("The answer is larger than " + limit / (1024 * 1024) + " MB");
      }
      return data;
    }
  }

  /** The length an answer says it has, or -1 if it says none. */
  private static long contentLength(HttpResponse<?> r) {
    return r.headers().firstValueAsLong("content-length").orElse(-1);
  }

  /** An answer over the limit {@link #read} was given. */
  static final class TooLarge extends IOException {
    private static final long serialVersionUID = 1L;

    TooLarge(String what) {
      super(what);
    }
  }

  /** Whether an address is on the same scheme, host and port as the Graph address. */
  boolean sameOrigin(String url) {
    return origin(url).equals(origin(base));
  }

  /**
   * The one check before the access token is sent: the address must parse, have no user info, be on
   * exactly the scheme, host and port of the Graph address (the only host on the allow-list), and
   * have no {@code .} or {@code ..} path segment (also written {@code %2e}, with a {@code ;…}
   * parameter, before the {@code :} that ends a drive item's path, or between an encoded {@code
   * /} or {@code \} ({@code %2f}, {@code %5c})), which could climb out of the API. Every call with
   * the token goes through here: paths built by the nodes, the Graph Request node's path or whole
   * address, and the {@code @odata.nextLink} of a page. The error names the address, never the
   * token.
   */
  void checkAddress(String url) throws NodeError {
    URI u;
    try {
      u = new URI(url);
    } catch (java.net.URISyntaxException e) {
      throw new NodeError("Invalid address " + url + ": " + e.getReason());
    }
    if (u.getRawUserInfo() != null || !sameOrigin(url) || u.getHost() == null) {
      throw new NodeError(
          "The access token is only sent to Graph (" + origin(base) + "), not to " + url);
    }
    String path = u.getRawPath() == null ? "" : u.getRawPath();
    // Defence in depth: a server or proxy may decode an encoded /, \, : or ; and may drop a
    // ;parameter from a segment, so those are undone before looking for . and .. segments.
    String decoded =
        path.replaceAll("(?i)%2f|%5c", "/").replaceAll("(?i)%3a|%3b", ";").replace('\\', '/');
    for (String segment : decoded.split("/", -1)) {
      String s = segment.replaceFirst("[;:].*", "").replaceAll("(?i)%2e", ".");
      if (s.equals(".") || s.equals("..")) {
        throw new NodeError(
            "The address " + url + " has a '" + s + "' segment; Graph paths never need one");
      }
    }
  }

  /** scheme://host:port of an address, with default ports filled in. */
  static String origin(String url) {
    try {
      URI u = URI.create(url);
      String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
      int port = u.getPort() >= 0 ? u.getPort() : scheme.equals("https") ? 443 : 80;
      return scheme + "://" + (u.getHost() == null ? "" : u.getHost().toLowerCase()) + ":" + port;
    } catch (IllegalArgumentException e) {
      return "invalid";
    }
  }

  /** Whether Retry-After asks for longer than one wait of a call may take. */
  private static boolean asksForMore(String retryAfter) {
    Duration asked = retryAfter(retryAfter);
    return asked != null && asked.toSeconds() > MAX_WAIT_SECONDS;
  }

  /** The wait a Retry-After header asks for in seconds, or null. */
  static Duration retryAfter(String header) {
    if (header == null || !header.strip().matches("\\d{1,9}")) {
      return null;
    }
    return Duration.ofSeconds(Long.parseLong(header.strip()));
  }

  /**
   * How long to wait: what Retry-After says (seconds), else 1, 2, 4 ... seconds; at most a minute.
   */
  static long waitMillis(String retryAfter, int attempt) {
    long seconds = 1L << Math.min(attempt - 1, 6);
    if (retryAfter != null && retryAfter.strip().matches("\\d+")) {
      seconds = Long.parseLong(retryAfter.strip());
    }
    return Math.min(MAX_WAIT_SECONDS, Math.max(0, seconds)) * 1000;
  }

  static GraphException error(int status, byte[] body, Map<String, String> headers) {
    String code = "";
    String message = "";
    String requestId = headers.getOrDefault("request-id", "");
    try {
      JsonNode e = JSON.readTree(body).path("error");
      code = e.path("code").asString("");
      message = e.path("message").asString("");
      if (requestId.isEmpty()) {
        requestId = e.path("innerError").path("request-id").asString("");
      }
    } catch (RuntimeException ignored) {
      // Not JSON: keep what we have.
    }
    if (message.isEmpty()) {
      String text = new String(body, StandardCharsets.UTF_8).strip().replaceAll("\\s+", " ");
      message = text.isEmpty() ? "no message" : text.substring(0, Math.min(300, text.length()));
    }
    return new GraphException(
        status, code, message, requestId, retryAfter(headers.get("retry-after")));
  }

  /** A full address from a path such as {@code /me/messages} (or an address given whole). */
  String url(String pathOrUrl, Map<String, String> query) {
    String u =
        pathOrUrl.startsWith("http://") || pathOrUrl.startsWith("https://")
            ? pathOrUrl
            : base + (pathOrUrl.startsWith("/") ? "" : "/") + pathOrUrl;
    if (query == null || query.isEmpty()) {
      return u;
    }
    StringBuilder b = new StringBuilder(u).append(u.contains("?") ? '&' : '?');
    boolean first = true;
    for (Map.Entry<String, String> e : query.entrySet()) {
      if (e.getValue() == null) {
        continue;
      }
      if (!first) {
        b.append('&');
      }
      first = false;
      b.append(e.getKey())
          .append('=')
          .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8).replace("+", "%20"));
    }
    return b.toString();
  }

  /** An object with the given text fields, for building request bodies. */
  static ObjectNode object() {
    return JSON.createObjectNode();
  }
}
