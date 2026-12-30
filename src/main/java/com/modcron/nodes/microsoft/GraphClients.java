// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;

/**
 * Makes the {@link GraphClient} of a node from its service field.
 *
 * <p>The service field names a service of type {@code microsoft-365}; the engine gives a current
 * access token for it and refreshes it when needed.
 */
final class GraphClients {
  private GraphClients() {}

  /**
   * The Graph address. A test hook, outside the server's settings: the system property {@code
   * modcron-test.microsoft.graph-base} points it at a fake Graph server.
   */
  static volatile String base =
      System.getProperty("modcron-test.microsoft.graph-base", GraphClient.DEFAULT_BASE);

  /**
   * Tests only: when set, every client waits between tries with this instead (so tests need not
   * wait). Null in production.
   */
  static volatile GraphClient.Sleeper sleeper;

  /**
   * The client of a processing node, for use inside {@code onMessage}: it waits between tries with
   * {@code host.sleep}, which does not count towards the time limit per message and which the
   * engine ends on a reset, deploy or stop ({@code WaitCancelled} then passes through).
   */
  static GraphClient of(NodeHost<?> host, String service) throws NodeError {
    return of(host, service, false);
  }

  /** As {@link #of(NodeHost, String)}, for the v1.0 API or the beta API. */
  static GraphClient of(NodeHost<?> host, String service, boolean beta) throws NodeError {
    return of(host, service, beta, millis -> host.sleep(java.time.Duration.ofMillis(millis)));
  }

  /**
   * The client of a trigger, which has no {@code host.sleep}: it waits between tries with {@code
   * wait}, which must end (with an {@link InterruptedException}) when the trigger stops, never a
   * plain {@code Thread.sleep} that a stop cannot end.
   */
  static GraphClient of(NodeHost<?> host, String service, boolean beta, GraphClient.Sleeper wait)
      throws NodeError {
    String name = name(service);
    return of(host, name, beta, wait, tokens(host, name));
  }

  /** What a node says of a Microsoft 365 service nobody has signed in (yet, or any more). */
  static String notSignedIn(String service) {
    return "Microsoft 365 is not signed in yet: open the service '"
        + service
        + "' in Settings › Services and press Sign in.";
  }

  /**
   * The access token of a service from the server. {@link com.modcron.node.NeedsSigningIn} passes
   * as it is; any other failure to get one may pass by itself and becomes a {@link
   * TokenUnavailable}, with the same message.
   */
  static TokenSource tokens(NodeHost<?> host, String name) {
    return () -> {
      try {
        return host.accessToken(name);
      } catch (com.modcron.node.NeedsSigningIn e) {
        throw new com.modcron.node.NeedsSigningIn(e.service(), notSignedIn(name)); // our words, not the server's ids
      } catch (NodeError e) {
        throw new TokenUnavailable(e); // may pass by itself
      }
    };
  }

  /** The service's name as the engine knows it. */
  static String name(String service) throws NodeError {
    if (service == null || service.isBlank()) {
      throw new BadSetting("No service is chosen");
    }
    return service.strip();
  }

  /**
   * As {@link #of(NodeHost, String, boolean, GraphClient.Sleeper)}, signing with {@code tokens}.
   */
  static GraphClient of(
      NodeHost<?> host, String service, boolean beta, GraphClient.Sleeper wait, TokenSource tokens)
      throws NodeError {
    String name = name(service);
    String root =
        beta && base.endsWith("/v1.0") ? base.substring(0, base.length() - 5) + "/beta" : base;
    return new GraphClient(
        Http.of(host.httpClient()),
        root,
        tokens,
        java.time.Duration.ofSeconds(60),
        5,
        sleeper != null ? sleeper : wait,
        host.log()::info)
        .reportingTo(reporter(host, name));
  }

  /** Says how the service is doing to the host, which keeps one line per service. */
  static GraphClient.ServiceStatus reporter(NodeHost<?> host, String name) {
    return new GraphClient.ServiceStatus() {
      @Override
      public void error(String words) {
        say(com.modcron.node.ServiceHealth.ERROR, words);
      }

      @Override
      public void ok() {
        say(com.modcron.node.ServiceHealth.OK, "");
      }

      private void say(com.modcron.node.ServiceHealth health, String words) {
        try {
          host.serviceStatus(name, health, words);
        } catch (IllegalArgumentException e) {
          // the name is not one of this node's service fields: nothing to say it about
        }
      }
    };
  }
}
