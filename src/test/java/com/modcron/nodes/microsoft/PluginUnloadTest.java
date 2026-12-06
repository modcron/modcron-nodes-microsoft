// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Context;
import com.modcron.node.ScheduledRun;
import com.modcron.node.TriggerHost;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Replacing the plugin on a running server must free the old plugin's class loader.
 * The loader is built as the
 * server builds one: the plugin's own classes first, the Node API, Jackson and the JDK from the
 * host. Each round loads the plugin afresh, calls Graph through its client (with the HTTP client on
 * its executor of virtual threads), starts a Mail In poller (its poll at start and a tick), stops
 * it, and closes the loader. After the rounds and a few collections no old loader may be reachable:
 * nothing static of the JDK (the HTTP client's selector thread, its executor's threads) holds one.
 */
class PluginUnloadTest {

  static final class PluginLoader extends URLClassLoader {
    private static final List<String> HOST =
        List.of(
            "java.",
            "javax.",
            "jdk.",
            "sun.",
            "com.sun.",
            "com.modcron.node.",
            "com.modcron.testing.",
            "com.modcron.engine.",
            "tools.jackson.",
            "com.fasterxml.",
            "org.slf4j.",
            "org.junit.",
            "org.assertj.",
            "org.opentest4j.");

    PluginLoader(URL[] urls) {
      super(urls, PluginUnloadTest.class.getClassLoader());
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (HOST.stream().anyMatch(name::startsWith)) {
        return super.loadClass(name, resolve);
      }
      synchronized (getClassLoadingLock(name)) {
        Class<?> c = findLoadedClass(name);
        if (c == null) {
          try {
            c = findClass(name);
          } catch (ClassNotFoundException e) {
            return super.loadClass(name, resolve);
          }
        }
        if (resolve) {
          resolveClass(c);
        }
        return c;
      }
    }
  }

  /** The plugin's classes and libraries: the class path without the test classes. */
  static URL[] pluginClasspath() throws Exception {
    List<URL> urls = new ArrayList<>();
    for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
      if (entry.endsWith("test-classes") || entry.endsWith("test-classes/")) {
        continue;
      }
      urls.add(new File(entry).toURI().toURL());
    }
    return urls.toArray(new URL[0]);
  }

  static Method method(Class<?> c, String name, Class<?>... types) throws Exception {
    Method m = c.getDeclaredMethod(name, types);
    m.setAccessible(true);
    return m;
  }

  /** One use of a freshly loaded plugin: the Graph client, then a Mail In poller, then stop. */
  static void useOnce(ClassLoader cl) throws Exception {
    Class<?> configType = cl.loadClass("com.modcron.nodes.microsoft.MsMailIn$Config");
    assertThat(configType.getClassLoader()).isSameAs(cl);
    var components = configType.getRecordComponents();
    Class<?>[] types = new Class<?>[components.length];
    for (int i = 0; i < types.length; i++) {
      types[i] = components[i].getType();
    }
    Record config =
        (Record)
            configType
                .getDeclaredConstructor(types)
                .newInstance("conn", "me", "inbox", 60, "emit-existing", false, null, null);
    TestHost<Record> host = new TestHost<>(config);
    host.secrets.put("conn", "tok");
    host.recordFailures = true;

    // The client, as a processing node uses it.
    Class<?> clients = cl.loadClass("com.modcron.nodes.microsoft.GraphClients");
    Object client =
        method(clients, "of", com.modcron.node.NodeHost.class, String.class)
            .invoke(null, host, "conn");
    assertThat(client.getClass().getClassLoader()).isSameAs(cl);
    method(client.getClass(), "get", String.class, Map.class).invoke(client, "/me", null);

    // A poller: its poll at start (on its own thread), then a tick; then stop.
    Class<?> mailIn = cl.loadClass("com.modcron.nodes.microsoft.MsMailIn");
    Object node = mailIn.getDeclaredConstructor().newInstance();
    method(mailIn, "start", TriggerHost.class).invoke(node, host);
    long end = System.nanoTime() + 5_000_000_000L;
    while (host.contexts.getOrDefault(Context.Level.NODE, Map.of()).get("delta") == null
        && System.nanoTime() < end) {
      Thread.sleep(10);
    }
    PollTicks.whenIdle(host, new ScheduledRun(Instant.now(), Instant.now()));
    method(mailIn, "stop", TriggerHost.class).invoke(node, host);
    assertThat(host.emitted).hasSize(1);
    assertThat(host.failures).isEmpty();
  }

  /** One plugin load, in its own frame so that no local variable keeps the loader alive. */
  static WeakReference<ClassLoader> round(URL[] urls) throws Exception {
    PluginLoader cl = new PluginLoader(urls);
    Throwable[] failure = new Throwable[1];
    Thread worker =
        new Thread(() -> {
          try {
            useOnce(cl);
          } catch (Throwable e) {
            failure[0] = e;
          }
        });
    worker.start();
    worker.join();
    if (failure[0] != null) {
      throw new AssertionError("a round failed", failure[0]);
    }
    cl.close();
    return new WeakReference<>(cl);
  }

  @Test
  void replacingThePluginFiveTimesFreesEveryOldClassLoader() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    String[] base = new String[1];
    server.createContext(
        "/",
        ex -> {
          ex.getRequestBody().readAllBytes();
          String body =
              ex.getRequestURI().getPath().endsWith("/delta")
                  ? "{\"value\":[{\"id\":\"m1\"}],\"@odata.deltaLink\":\""
                      + base[0]
                      + "/me/mailFolders/inbox/messages/delta?$deltatoken=1\"}"
                  : "{\"id\":\"me\"}";
          if (ex.getRequestURI().getRawQuery() != null
              && ex.getRequestURI().getRawQuery().contains("deltatoken")) {
            body = "{\"value\":[],\"@odata.deltaLink\":\"" + base[0] + "/x?$deltatoken=1\"}";
          }
          byte[] b = body.getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().add("Content-Type", "application/json");
          ex.sendResponseHeaders(200, b.length);
          ex.getResponseBody().write(b);
          ex.close();
        });
    server.start();
    base[0] = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1.0";
    // A fresh GraphClients reads its address from this property when its class is loaded.
    String before = System.setProperty("modcron-test.microsoft.graph-base", base[0]);
    List<WeakReference<ClassLoader>> loaders = new ArrayList<>();
    try {
      URL[] urls = pluginClasspath();
      for (int i = 0; i < 5; i++) {
        loaders.add(round(urls));
      }
    } finally {
      server.stop(0);
      if (before == null) {
        System.clearProperty("modcron-test.microsoft.graph-base");
      } else {
        System.setProperty("modcron-test.microsoft.graph-base", before);
      }
    }
    // up to 60 s, ending as soon as all are gone: under a heavy load (55-60 on 20 cores) the HTTP
    // clients' and the script engine's threads that hold a loader until they wind down got a third
    // of the time and two were still there after 30 s (modcron-nodes, 4 Dec)
    String hooksBefore = shutdownHooks();
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
    long alive;
    do {
      System.gc();
      Thread.sleep(200);
      alive = loaders.stream().filter(r -> r.get() != null).count();
    } while (alive > 0 && System.nanoTime() < deadline);
    String held =
        alive == 0
            ? ""
            : whatHolds(loaders)
                + "\nshutdown hooks: before "
                + hooksBefore
                + "; now "
                + shutdownHooks();
    assertThat(alive).as("old plugin class loaders still reachable after 60 s; %s", held).isZero();
  }

  /**
   * On failure: the live threads tied to a loader still reachable (their context class loader, or
   * their own class, from it), with their top frames, and a heap dump in target/ to read the rest.
   */
  static String whatHolds(List<WeakReference<ClassLoader>> loaders) {
    java.util.Set<ClassLoader> alive =
        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    for (WeakReference<ClassLoader> r : loaders) {
      ClassLoader l = r.get();
      if (l != null) alive.add(l);
    }
    StringBuilder out = new StringBuilder("threads tied to them:");
    int n = 0;
    for (var e : Thread.getAllStackTraces().entrySet()) {
      Thread t = e.getKey();
      ClassLoader ctx = t.getContextClassLoader();
      boolean tied =
          (ctx != null && alive.contains(ctx)) || alive.contains(t.getClass().getClassLoader());
      if (!tied) continue;
      n++;
      out.append("\n  ")
          .append(t.getName())
          .append(" (")
          .append(t.getState())
          .append(", context ")
          .append(ctx)
          .append(")");
      StackTraceElement[] frames = e.getValue();
      for (int k = 0; k < Math.min(8, frames.length); k++)
        out.append("\n      at ").append(frames[k]);
    }
    if (n == 0) out.append(" none (something else holds them: see the heap dump)");
    alive.clear();
    try {
      java.nio.file.Files.createDirectories(java.nio.file.Path.of("target"));
      String dump = "target/plugin-unload-" + System.currentTimeMillis() + ".hprof";
      java.lang.management.ManagementFactory.getPlatformMXBean(
              com.sun.management.HotSpotDiagnosticMXBean.class)
          .dumpHeap(dump, true);
      out.append("\nheap dump: ").append(dump);
    } catch (Exception | Error x) {
      out.append("\nno heap dump: ").append(x);
    }
    return out.toString();
  }

  /**
   * The JVM's shutdown hooks: how many, and their threads' names (a library's hook holds its class
   * loader, and a hook thread is never started, so no thread listing shows it: dnsjava).
   */
  @SuppressWarnings("unchecked")
  static String shutdownHooks() {
    try {
      var f = Class.forName("java.lang.ApplicationShutdownHooks").getDeclaredField("hooks");
      f.setAccessible(true);
      java.util.Map<Thread, Thread> hooks = (java.util.Map<Thread, Thread>) f.get(null);
      synchronized (Class.forName("java.lang.ApplicationShutdownHooks")) {
        return hooks.size() + " " + hooks.keySet().stream().map(Thread::getName).sorted().toList();
      }
    } catch (ReflectiveOperationException | RuntimeException e) {
      return "unknown (" + e + ")";
    }
  }
}
