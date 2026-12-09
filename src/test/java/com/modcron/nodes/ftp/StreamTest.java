// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Streams in and out of the FTP nodes in a real engine: any size, never held whole, whole or not at all. */
class StreamTest {
  static TestServer server;
  static final int MIB = 1024 * 1024;
  static final Duration LIMIT = Duration.ofSeconds(90);

  @BeforeAll
  static void up() throws Exception {
    server = new TestServer(Settings.EXPLICIT);
  }

  @AfterAll
  static void down() {
    server.close();
  }

  static String sha(Path p) throws Exception {
    var d = Flows.sha();
    try (var in = Files.newInputStream(p)) {
      byte[] b = new byte[64 * 1024];
      int n;
      while ((n = in.read(b)) >= 0) d.update(b, 0, n);
    }
    return Flows.hex(d.digest());
  }

  static void noTempFiles() throws Exception {
    try (Stream<Path> s = Files.walk(server.home)) {
      assertThat(s.map(p -> p.getFileName().toString()).filter(n -> n.contains(".modcron-"))).isEmpty();
    }
  }

  /** fire -> generator -stream-> FTP Put (path from the stream's message) -> sink "done"; errors to "error". */
  Flows putFlow(long bytes, Long failAfter) {
    Map<String, Object> gen = new HashMap<>();
    gen.put("bytes", bytes);
    if (failAfter != null) gen.put("failAfter", failAfter);
    return new Flows(0)
        .service("srv", server.trusting())
        .node("fire", "ftp-test-fire", Map.of())
        .node("gen", "ftp-test-gen", gen)
        .node("put", "ftp-put", Map.of("service", "srv", "path", "/up/{{payload.name}}", "resultPath", "payload.ftp"))
        .wire("fire", "out", "gen")
        .pipe("gen", "stream", "put", "body")
        .sink("done", "put", "out")
        .sink("error", "put", "error")
        .sink("generr", "gen", "error");
  }

  @Test
  void aStreamIsPutWholeAtEverySize() throws Exception {
    Files.createDirectories(server.home.resolve("up"));
    for (long size : new long[] {0, 1000, 5L * MIB, 40L * MIB + 3}) {
      try (Flows f = putFlow(size, null)) {
        f.deploy();
        f.fire("fire", "{\"name\":\"s" + size + "\"}");
        var got = f.await("done", 1, LIMIT).getFirst();
        assertThat(got.payload().path("ftp").path("size").asLong()).isEqualTo(size);
        assertThat(got.payload().path("ftp").path("path").asString()).isEqualTo("/up/s" + size);
        Thread.sleep(100);
        assertThat(Files.size(server.home.resolve("up/s" + size))).isEqualTo(size);
        assertThat(sha(server.home.resolve("up/s" + size))).isEqualTo(Flows.GENERATED.get("s" + size));
      }
    }
    noTempFiles();
  }

  @Test
  void aStreamThatFailsLeavesTheOldFileAndNoTemporaryFile() throws Exception {
    Files.createDirectories(server.home.resolve("up"));
    Files.writeString(server.home.resolve("up/broken"), "the old content");
    try (Flows f = putFlow(8L * MIB, 3L * MIB)) {
      f.deploy();
      f.fire("fire", "{\"name\":\"broken\"}");
      var err = f.await("generr", 1, LIMIT).getFirst();
      assertThat(err.error()).contains("the generator fails after");
      Thread.sleep(1500);
    }
    assertThat(server.home.resolve("up/broken")).hasContent("the old content");
    noTempFiles();
  }

  @Test
  void aStreamIsReadWholeAtEverySizeAndTheMessageItStartsFromHasTheDetails() throws Exception {
    for (long size : new long[] {0, 1000, 33L * MIB + 5}) {
      Path file = server.home.resolve("src" + size + ".bin");
      byte[] block = new byte[(int) Math.min(size, MIB)];
      new java.util.Random(size).nextBytes(block);
      try (var out = Files.newOutputStream(file)) {
        long left = size;
        while (left > 0) {
          int n = (int) Math.min(left, block.length);
          out.write(block, 0, n);
          left -= n;
        }
      }
      try (Flows f =
          new Flows(0)
              .service("srv", server.trusting())
              .node("fire", "ftp-test-fire", Map.of())
              .node("get", "ftp-get", Map.of("service", "srv", "path", "/{{payload.name}}", "readAs", "stream", "resultPath", "payload.file"))
              .node("drain", "ftp-test-drain", Map.of())
              .wire("fire", "out", "get")
              .pipe("get", "stream", "drain", "in")
              .sink("done", "drain", "out")
              .sink("error", "get", "error")) {
        f.deploy();
        f.fire("fire", "{\"name\":\"src" + size + ".bin\"}");
        var got = f.await("done", 1, LIMIT).getFirst();
        assertThat(got.payload().path("bytes").asLong()).isEqualTo(size);
        assertThat(got.payload().path("sha256").asString()).isEqualTo(sha(file));
        assertThat(got.payload().path("file").path("size").asLong()).isEqualTo(size);
        assertThat(got.payload().path("file").path("path").asString()).isEqualTo("/src" + size + ".bin");
      }
    }
  }

  @Test
  void aFileGoesFromOneFolderToAnotherByStreamWithNothingHeldWhole() throws Exception {
    Files.createDirectories(server.home.resolve("copies"));
    Path src = server.home.resolve("original.bin");
    byte[] block = new byte[MIB];
    new java.util.Random(11).nextBytes(block);
    try (var out = Files.newOutputStream(src)) {
      for (int i = 0; i < 20; i++) out.write(block);
    }
    try (Flows f =
        new Flows(0)
            .service("srv", server.trusting())
            .node("fire", "ftp-test-fire", Map.of())
            .node("get", "ftp-get", Map.of("service", "srv", "path", "/original.bin", "readAs", "stream"))
            .node("put", "ftp-put", Map.of("service", "srv", "path", "/copies/copy.bin", "mode", "create-new"))
            .wire("fire", "out", "get")
            .pipe("get", "stream", "put", "body")
            .sink("done", "put", "out")
            .sink("error", "put", "error")) {
      f.deploy();
      f.fire("fire", "{}");
      var got = f.await("done", 1, LIMIT).getFirst();
      assertThat(got.payload().path("size").asLong()).isEqualTo(20L * MIB);
    }
    assertThat(sha(server.home.resolve("copies/copy.bin"))).isEqualTo(sha(src));
    noTempFiles();
  }

  @Test
  void aReadThatIsCutShortFailsTheStreamAndNothingIsPut() throws Exception {
    try (Stub stub = new Stub().on("RETR", Stub.Do.DROP);
        Flows f =
            new Flows(0)
                .service("srv", stub.service(3))
                .node("fire", "ftp-test-fire", Map.of())
                .node("get", "ftp-get", Map.of("service", "srv", "path", "/big.bin", "readAs", "stream"))
                .node("drain", "ftp-test-drain", Map.of())
                .wire("fire", "out", "get")
                .pipe("get", "stream", "drain", "in")
                .sink("done", "drain", "out")
                .sink("error", "get", "error")
                .sink("drainerr", "drain", "error")) {
      f.deploy();
      f.fire("fire", "{}");
      var err = f.await("error", 1, LIMIT).getFirst();
      assertThat(err.error()).contains("/big.bin").containsAnyOf("ended after", "FTP connection was lost", "closed the FTP connection");
      assertThat(Flows.GOT.stream().filter(g -> g.sink().equals("done"))).isEmpty();
    }
  }
}
