// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.lang.ref.WeakReference;
import java.net.URL;
import java.net.URLClassLoader;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Replacing the plugin on a running server must free the old plugin's class loader. The loader is
 * built as the server builds one (the plugin's own classes and libraries first, the Node API,
 * Jackson and the JDK from the host). Each round attaches to the pool of a service, borrows a
 * connection (plain FTP and FTPS), uses it, gives it back and lets go, twice, on a worker thread
 * of its own, as nodes would; after the rounds and a few collections no old loader may be
 * reachable: the idle-connection thread and the connections have ended.
 */
class PluginUnloadTest {

  static final class PluginLoader extends URLClassLoader {
    private static final List<String> HOST =
        List.of("java.", "javax.", "jdk.", "sun.", "com.modcron.node.", "com.modcron.testing.", "com.modcron.engine.", "tools.jackson.", "com.fasterxml.", "org.junit.", "org.assertj.", "org.opentest4j.");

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

  /** One node's life in the plugin's own class loader: attach to a pool, borrow, use, give back, let go. */
  static void callOnce(ClassLoader cl, int port, String mode, String trusted) throws Exception {
    Class<?> service = cl.loadClass("com.modcron.nodes.ftp.FtpService");
    Object svc = service.getDeclaredConstructors()[0].newInstance("127.0.0.1", port, TestServer.USER, TestServer.PASSWORD, mode, 5, 2, null, trusted);
    Class<?> settings = cl.loadClass("com.modcron.nodes.ftp.Settings");
    Class<?> pool = cl.loadClass("com.modcron.nodes.ftp.Pool");
    Class<?> session = cl.loadClass("com.modcron.nodes.ftp.Session");
    var of = settings.getDeclaredMethod("of", service);
    of.setAccessible(true);
    Object s = of.invoke(null, svc);
    var attach = pool.getDeclaredMethod("attach", settings);
    attach.setAccessible(true);
    Object p = attach.invoke(null, s);
    var borrow = pool.getDeclaredMethod("borrow", Duration.class);
    borrow.setAccessible(true);
    var release = pool.getDeclaredMethod("release", session);
    release.setAccessible(true);
    var detach = pool.getDeclaredMethod("detach");
    detach.setAccessible(true);
    var list = session.getDeclaredMethod("list", String.class, int.class);
    list.setAccessible(true);
    try {
      Object one = borrow.invoke(p, Duration.ofSeconds(20));
      assertThat((List<?>) list.invoke(one, "/", 100)).isNotNull();
      release.invoke(p, one);
    } finally {
      detach.invoke(p);
    }
  }

  /** One plugin load, in its own frame so that no local variable keeps the loader alive. */
  static WeakReference<ClassLoader> round(URL[] urls, TestServer plain, TestServer secure) throws Exception {
    PluginLoader cl = new PluginLoader(urls);
    Throwable[] failure = new Throwable[1];
    Thread worker =
        new Thread(() -> {
          try {
            callOnce(cl, plain.port, Settings.PLAIN, null);
            callOnce(cl, secure.port, Settings.EXPLICIT, secure.fingerprint);
            callOnce(cl, plain.port, Settings.PLAIN, null);
          } catch (Throwable e) {
            failure[0] = e;
          }
        });
    worker.start();
    worker.join();
    if (failure[0] != null) {
      throw new AssertionError("a call failed", failure[0]);
    }
    cl.close();
    return new WeakReference<>(cl);
  }

  @Test
  void replacingThePluginFiveTimesFreesEveryOldClassLoader() throws Exception {
    List<WeakReference<ClassLoader>> loaders = new ArrayList<>();
    try (TestServer plain = new TestServer(Settings.PLAIN);
        TestServer secure = new TestServer(Settings.EXPLICIT)) {
      URL[] urls = pluginClasspath();
      for (int i = 0; i < 5; i++) {
        loaders.add(round(urls, plain, secure));
      }
    }
    // up to 60 s, ending as soon as all are gone: under a heavy load threads that hold a loader
    // until they wind down get little time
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
   * loader, and a hook thread is never started, so no thread listing shows it: the dnsjava case).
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
