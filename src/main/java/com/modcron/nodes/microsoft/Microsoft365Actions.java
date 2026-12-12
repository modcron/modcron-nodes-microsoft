// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.ActionAnswer;
import com.modcron.node.ControlAction;
import com.modcron.node.NeedsSigningIn;
import com.modcron.node.NodeError;
import com.modcron.node.ServiceActionHost;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import javax.net.ssl.SSLException;
import tools.jackson.databind.JsonNode;

/**
 * The actions of the {@code microsoft-365} service type. "Test" asks Microsoft Graph who the
 * service is signed in as ({@code GET /me}) and says so. It reads only: nothing is changed at
 * Microsoft, and the token is never put in an answer or a log line.
 */
public final class Microsoft365Actions {
  /** The most seconds the call to Graph may take. */
  static final Duration TIMEOUT = Duration.ofSeconds(15);

  /** The most bytes of Graph's answer that are read. */
  static final int MAX_ANSWER_BYTES = 64 * 1024;

  /** The most characters of a name or address that go into an answer. */
  static final int MAX_NAME_CHARS = 200;

  static final String SIGN_IN_AGAIN =
      "Sign-in is needed again: Microsoft no longer accepts this service's sign-in. Use \"Sign in"
          + " again\" on the service, then test it once more.";

  private final String base;
  private final Duration timeout;

  /** Used by the server. */
  public Microsoft365Actions() {
    this(GraphClient.DEFAULT_BASE, TIMEOUT);
  }

  /** For tests: another Graph address and wait. */
  Microsoft365Actions(String base, Duration timeout) {
    this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    this.timeout = timeout;
  }

  @ControlAction(
      value = "test",
      label = "Test",
      description =
          "Asks Microsoft who this service is signed in as. Changes nothing at Microsoft.")
  public ActionAnswer test(ServiceActionHost<Microsoft365> host) {
    String token;
    try {
      token = host.accessToken();
    } catch (NeedsSigningIn e) {
      host.log().info("Test: the service needs signing in again.");
      return ActionAnswer.text(SIGN_IN_AGAIN);
    } catch (NodeError e) {
      host.log().info("Test: no access token could be had.");
      return ActionAnswer.text(
          "Could not get an access token, so Microsoft was not asked ("
              + plain(e.getMessage())
              + "). Check the server's connection to Microsoft's sign-in address and test again.");
    }
    if (token == null || token.isBlank()) {
      return ActionAnswer.text(SIGN_IN_AGAIN);
    }

    HttpResponse<InputStream> response;
    try {
      HttpClient http = Http.of(host.httpClient());
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(base + "/me?$select=displayName,userPrincipalName"))
              .timeout(timeout)
              .header("Authorization", "Bearer " + token)
              .header("Accept", "application/json")
              .GET()
              .build();
      response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return ActionAnswer.text("The test was interrupted before Microsoft answered.");
    } catch (HttpConnectTimeoutException e) {
      return unreachable(host, "did not accept a connection in time");
    } catch (java.net.http.HttpTimeoutException e) {
      return unreachable(host, "did not answer in time");
    } catch (SSLException e) {
      return unreachable(host, "has a certificate this server does not trust");
    } catch (IOException e) {
      return unreachable(host, "could not be reached");
    } catch (RuntimeException e) {
      return unreachable(host, "could not be asked");
    }

    byte[] body;
    try (InputStream in = response.body()) {
      body = in.readNBytes(MAX_ANSWER_BYTES + 1);
    } catch (IOException e) {
      host.log().info("Test: Microsoft's answer was cut off.");
      return ActionAnswer.text(
          "Microsoft's answer was cut off before it was complete. Nothing was changed. Test again.");
    }

    int status = response.statusCode();
    host.log().info("Test: Microsoft answered " + status + ".");
    if (status == 401) {
      return ActionAnswer.text(SIGN_IN_AGAIN);
    }
    if (status == 403) {
      return ActionAnswer.text(
          "Microsoft refused to say who is signed in (403): the account or the app lacks the User.Read"
              + " permission. Check the app's permissions, sign in again, and test once more.");
    }
    if (status == 429 || status >= 500) {
      return ActionAnswer.text(
          "Microsoft is busy or unavailable at the moment (answered "
              + status
              + "). Nothing was changed. Test again in a few minutes.");
    }
    if (status != 200) {
      return ActionAnswer.text(
          "Microsoft answered " + status + " where it should have said who is signed in.");
    }
    if (body.length > MAX_ANSWER_BYTES) {
      return ActionAnswer.text("Microsoft's answer was larger than expected, so it was not read.");
    }

    JsonNode me;
    try {
      me = Json.MAPPER.readTree(body);
    } catch (RuntimeException e) {
      return ActionAnswer.text(
          "Microsoft answered, but not with an account the test could read. Something between this"
              + " server and Microsoft may be answering in its place.");
    }
    String name = text(me, "displayName");
    String upn = text(me, "userPrincipalName");
    if (name.isEmpty() && upn.isEmpty()) {
      return ActionAnswer.text("Microsoft answered, but did not say who is signed in.");
    }
    if (name.isEmpty()) {
      return ActionAnswer.text("Signed in as " + upn);
    }
    if (upn.isEmpty()) {
      return ActionAnswer.text("Signed in as " + name);
    }
    return ActionAnswer.text("Signed in as " + name + " (" + upn + ")");
  }

  private ActionAnswer unreachable(ServiceActionHost<Microsoft365> host, String how) {
    host.log().info("Test: Microsoft Graph could not be reached.");
    return ActionAnswer.text(
        "Microsoft Graph " + how + ". Nothing was changed. Check this server's connection (and its"
            + " proxy, if it uses one), then test again.");
  }

  private static String text(JsonNode node, String field) {
    JsonNode v = node == null ? null : node.get(field);
    if (v == null || !v.isString()) {
      return "";
    }
    return plain(v.asString());
  }

  /** One line of at most {@link #MAX_NAME_CHARS} characters, with no control characters. */
  private static String plain(String s) {
    if (s == null) {
      return "";
    }
    StringBuilder b = new StringBuilder();
    s.codePoints()
        .forEach(
            c -> {
              if (b.length() < MAX_NAME_CHARS) {
                b.appendCodePoint(Character.isISOControl(c) ? ' ' : c);
              }
            });
    return b.toString().strip();
  }
}
