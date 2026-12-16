// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import java.net.http.HttpClient;
import java.time.Duration;

/** What the tests use: a client without a host (the JDK's defaults); the plugin's own code always gets the host's. */
final class TestHttp {

  private TestHttp() {}

  static HttpClient plain() {
    return Http.of(HttpClient.newBuilder());
  }

  /** A Graph client over {@link #plain()}, logging no waits. */
  static GraphClient graph(
      String base, TokenSource tokens, Duration timeout, int maxTries, GraphClient.Sleeper sleeper) {
    return graph(base, tokens, timeout, maxTries, sleeper, line -> {});
  }

  static GraphClient graph(
      String base,
      TokenSource tokens,
      Duration timeout,
      int maxTries,
      GraphClient.Sleeper sleeper,
      java.util.function.Consumer<String> waitLog) {
    return new GraphClient(plain(), base, tokens, timeout, maxTries, sleeper, waitLog);
  }
}
