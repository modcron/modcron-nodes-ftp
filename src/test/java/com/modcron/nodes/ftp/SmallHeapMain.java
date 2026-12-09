// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Run by {@link SmallHeapTest} in a JVM of its own with a small heap, against a stand-in FTP
 * server in the same JVM. Prints one line for each answer: what was done, or "refused: " and the
 * words, and at the end "answers: N".
 *
 * <p>Kinds: {@code get} (two FTP Get nodes at once, each with the default size limit, 16 MiB,
 * reading a file of exactly that size into an attachment) and {@code streams} (two streams of 192
 * MiB put at once, then the two files read back as streams at once; sizes and SHA-256 are compared)
 * and {@code in} (two FTP In nodes at once, each downloading a file of exactly the default Largest
 * file, 8 MiB: each file arrives once, a node told "busy" looks again at its next turn).
 */
public final class SmallHeapMain {
  static final long STREAM = 192L << 20;

  public static void main(String[] args) throws Exception {
    String kind = args[0];
    long heapMib = Long.parseLong(args[1]);
    try (TestServer server = new TestServer(Settings.EXPLICIT)) {
      if (kind.equals("get")) get(server, heapMib);
      else if (kind.equals("in")) in(server, heapMib);
      else streams(server, heapMib);
    }
    System.exit(0);
  }

  static void get(TestServer server, long heapMib) throws Exception {
    long size = 16L << 20;
    try (var out = Files.newOutputStream(server.home.resolve("big.bin"))) {
      byte[] block = new byte[1 << 20];
      new java.util.Random(5).nextBytes(block);
      for (long n = 0; n < size; n += block.length) out.write(block);
    }
    try (Flows f =
        new Flows(heapMib << 17)
            .service("srv", server.trusting())
            .node("fire", "ftp-test-fire", Map.of())
            .node("a", "ftp-get", Map.of("service", "srv", "path", "/big.bin"))
            .node("b", "ftp-get", Map.of("service", "srv", "path", "/big.bin"))
            .wire("fire", "out", "a")
            .wire("fire", "out", "b")
            .sink("done-a", "a", "out")
            .sink("done-b", "b", "out")
            .sink("err-a", "a", "error")
            .sink("err-b", "b", "error")) {
      f.deploy();
      f.fire("fire", "{}");
      int answers = 0;
      long until = System.nanoTime() + Duration.ofSeconds(150).toNanos();
      java.util.Set<String> done = new java.util.HashSet<>();
      while (answers < 2 && System.nanoTime() < until) {
        for (String n : new String[] {"a", "b"}) {
          if (done.contains(n)) continue;
          var ok = Flows.GOT.stream().filter(g -> g.sink().equals("done-" + n)).findFirst();
          var err = Flows.GOT.stream().filter(g -> g.sink().equals("err-" + n)).findFirst();
          if (ok.isPresent()) {
            long got = ok.get().attachments().getOrDefault("big.bin", -1L);
            System.out.println(got == size ? "read" : "short: " + got);
            done.add(n);
            answers++;
          } else if (err.isPresent()) {
            System.out.println("refused: " + err.get().error());
            done.add(n);
            answers++;
          }
        }
        Thread.sleep(25);
      }
      System.out.println("answers: " + answers);
    }
  }

  static void in(TestServer server, long heapMib) throws Exception {
    long size = 8L << 20;
    for (String d : List.of("inA", "inB")) {
      Files.createDirectories(server.home.resolve(d));
      try (var out = Files.newOutputStream(server.home.resolve(d + "/big.bin"))) {
        byte[] block = new byte[1 << 20];
        new java.util.Random(d.hashCode()).nextBytes(block);
        for (long n = 0; n < size; n += block.length) out.write(block);
      }
    }
    try (Flows f =
        new Flows(heapMib << 17)
            .service("srv", server.trusting())
            .node("a", "ftp-in", Map.of("service", "srv", "folder", "/inA", "start", "every file first", "download", true, "pollSeconds", 5, "settle", false))
            .node("b", "ftp-in", Map.of("service", "srv", "folder", "/inB", "start", "every file first", "download", true, "pollSeconds", 5, "settle", false))
            .sink("done-a", "a", "out")
            .sink("done-b", "b", "out")) {
      f.deploy();
      int answers = 0;
      long until = System.nanoTime() + Duration.ofSeconds(150).toNanos();
      java.util.Set<String> done = new java.util.HashSet<>();
      while (answers < 2 && System.nanoTime() < until) {
        for (String n : new String[] {"a", "b"}) {
          if (done.contains(n)) continue;
          var ok = Flows.GOT.stream().filter(g -> g.sink().equals("done-" + n)).findFirst();
          if (ok.isPresent()) {
            long got = ok.get().attachments().getOrDefault("big.bin", -1L);
            System.out.println(got == size ? "read" : "short: " + got);
            done.add(n);
            answers++;
          }
        }
        Thread.sleep(25);
      }
      Thread.sleep(6000); // another look: nothing is sent twice
      long copies = Flows.GOT.stream().filter(g -> g.sink().startsWith("done-")).count();
      System.out.println(copies == 2 ? "once each" : "sent " + copies + " times");
      System.out.println("answers: " + answers);
    }
  }

  static void streams(TestServer server, long heapMib) throws Exception {
    Files.createDirectories(server.home.resolve("up"));
    int answers = 0;
    Map<String, String> generated = new java.util.HashMap<>();
    try (Flows f =
        new Flows(heapMib << 17)
            .service("srv", server.trusting())
            .node("fireA", "ftp-test-fire", Map.of())
            .node("fireB", "ftp-test-fire", Map.of())
            .node("genA", "ftp-test-gen", Map.of("bytes", STREAM))
            .node("genB", "ftp-test-gen", Map.of("bytes", STREAM))
            .node("putA", "ftp-put", Map.of("service", "srv", "path", "/up/{{payload.name}}"))
            .node("putB", "ftp-put", Map.of("service", "srv", "path", "/up/{{payload.name}}"))
            .wire("fireA", "out", "genA")
            .wire("fireB", "out", "genB")
            .pipe("genA", "stream", "putA", "body")
            .pipe("genB", "stream", "putB", "body")
            .sink("done-A", "putA", "out")
            .sink("done-B", "putB", "out")
            .sink("err-A", "putA", "error")
            .sink("err-B", "putB", "error")) {
      f.deploy();
      f.fire("fireA", "{\"name\":\"sA\"}");
      f.fire("fireB", "{\"name\":\"sB\"}");
      for (String n : List.of("A", "B")) {
        long until = System.nanoTime() + Duration.ofSeconds(200).toNanos();
        while (System.nanoTime() < until
            && Flows.GOT.stream().noneMatch(g -> g.sink().equals("done-" + n) || g.sink().equals("err-" + n))) {
          Thread.sleep(50);
        }
        var err = Flows.GOT.stream().filter(g -> g.sink().equals("err-" + n)).findFirst();
        var ok = Flows.GOT.stream().filter(g -> g.sink().equals("done-" + n)).findFirst();
        answers++;
        if (err.isPresent()) {
          System.out.println("refused: " + err.get().error());
        } else if (ok.isPresent()) {
          Path file = server.home.resolve("up/s" + n);
          Thread.sleep(200);
          generated.put("s" + n, Flows.GENERATED.get("s" + n));
          System.out.println(Files.size(file) == STREAM && StreamTest.sha(file).equals(Flows.GENERATED.get("s" + n)) ? "put" : "wrong: " + Files.size(file));
        } else {
          System.out.println("refused: nothing came in time");
        }
      }
    }
    try (Flows f =
        new Flows(heapMib << 17)
            .service("srv", server.trusting())
            .node("fireA", "ftp-test-fire", Map.of())
            .node("fireB", "ftp-test-fire", Map.of())
            .node("getA", "ftp-get", Map.of("service", "srv", "path", "/up/sA", "readAs", "stream"))
            .node("getB", "ftp-get", Map.of("service", "srv", "path", "/up/sB", "readAs", "stream"))
            .node("drainA", "ftp-test-drain", Map.of())
            .node("drainB", "ftp-test-drain", Map.of())
            .wire("fireA", "out", "getA")
            .wire("fireB", "out", "getB")
            .pipe("getA", "stream", "drainA", "in")
            .pipe("getB", "stream", "drainB", "in")
            .sink("done-A", "drainA", "out")
            .sink("done-B", "drainB", "out")
            .sink("err-A", "getA", "error")
            .sink("err-B", "getB", "error")) {
      Flows.GOT.clear();
      f.deploy();
      f.fire("fireA", "{}");
      f.fire("fireB", "{}");
      for (String n : List.of("A", "B")) {
        long until = System.nanoTime() + Duration.ofSeconds(200).toNanos();
        while (System.nanoTime() < until
            && Flows.GOT.stream().noneMatch(g -> g.sink().equals("done-" + n) || g.sink().equals("err-" + n))) {
          Thread.sleep(50);
        }
        var err = Flows.GOT.stream().filter(g -> g.sink().equals("err-" + n)).findFirst();
        var ok = Flows.GOT.stream().filter(g -> g.sink().equals("done-" + n)).findFirst();
        answers++;
        if (err.isPresent()) {
          System.out.println("refused: " + err.get().error());
        } else if (ok.isPresent()) {
          boolean same = ok.get().payload().path("bytes").asLong() == STREAM
              && ok.get().payload().path("sha256").asString().equals(generated.get("s" + n));
          System.out.println(same ? "drained" : "wrong: " + ok.get().payload());
        } else {
          System.out.println("refused: nothing came in time");
        }
      }
    }
    System.out.println("answers: " + answers);
  }
}
