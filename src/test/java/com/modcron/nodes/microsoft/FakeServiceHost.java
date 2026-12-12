// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.Logger;
import com.modcron.node.Network;
import com.modcron.node.NodeError;
import com.modcron.node.OwnSecrets;
import com.modcron.node.ServiceActionHost;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** A fake engine handle for a service's action: gives a token (or refuses) and keeps the log. */
final class FakeServiceHost implements ServiceActionHost<Microsoft365> {
  interface Token {
    String get() throws NodeError;
  }

  final List<String> logLines = new CopyOnWriteArrayList<>();
  private final Token token;

  FakeServiceHost(Token token) {
    this.token = token;
  }

  static FakeServiceHost withToken(String token) {
    return new FakeServiceHost(() -> token);
  }

  @Override
  public String serviceName() {
    return "work account";
  }

  @Override
  public String scope() {
    return "server";
  }

  @Override
  public Microsoft365 settings() {
    return new Microsoft365("common", "client-id", "client-secret-value", List.of("User.Read"));
  }

  @Override
  public String accessToken() throws NodeError {
    return token.get();
  }

  @Override
  public OwnSecrets ownSecrets() {
    throw new UnsupportedOperationException("not used by this action");
  }

  @Override
  public java.net.http.HttpClient.Builder httpClient() {
    return java.net.http.HttpClient.newBuilder();
  }

  @Override
  public Network network() {
    throw new UnsupportedOperationException("not used by this action");
  }

  @Override
  public Logger log() {
    return new Logger() {
      @Override
      public void debug(String message) {
        logLines.add(message);
      }

      @Override
      public void info(String message) {
        logLines.add(message);
      }

      @Override
      public void warn(String message) {
        logLines.add(message);
      }

      @Override
      public void error(String message, Throwable cause) {
        logLines.add(message + (cause == null ? "" : " " + cause));
      }
    };
  }
}
