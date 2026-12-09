// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import static com.modcron.nodes.ftp.Nodes.cfg;
import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.testing.NodeHarness;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** FTP Put: the three modes, the temporary name, and what a simulated run leaves alone. */
class PutTest {
  static TestServer server;

  @BeforeAll
  static void up() throws Exception {
    server = new TestServer(Settings.EXPLICIT);
  }

  @AfterAll
  static void down() {
    server.close();
  }

  static String read(String name) throws Exception {
    return Files.readString(server.home.resolve(name));
  }

  static void noTempFiles() throws Exception {
    try (Stream<Path> s = Files.list(server.home)) {
      assertThat(s.map(p -> p.getFileName().toString()).filter(n -> n.contains(".modcron-"))).isEmpty();
    }
  }

  @Test
  void replaceWritesTheTextOfThePayloadAndLeavesNoTemporaryFile() throws Exception {
    try (NodeHarness h = Nodes.of(FtpPut.class, server.trusting(), cfg("path", "/new.txt"))) {
      h.send("\"hello ftp\"");
      var out = h.next("out", Duration.ofSeconds(20));
      assertThat(out.payload().path("size").asLong()).isEqualTo(9);
      assertThat(out.payload().path("mode").asString()).isEqualTo("replace");
    }
    assertThat(read("new.txt")).isEqualTo("hello ftp");
    noTempFiles();
  }

  @Test
  void replaceOverAnExistingFileGivesTheNewContent() throws Exception {
    Files.writeString(server.home.resolve("over.txt"), "old old old old");
    try (NodeHarness h = Nodes.of(FtpPut.class, server.trusting(), cfg("path", "/over.txt"))) {
      h.send("\"new\"");
      h.next("out", Duration.ofSeconds(20));
    }
    assertThat(read("over.txt")).isEqualTo("new");
    noTempFiles();
  }

  @Test
  void anAttachmentIsWrittenAsItIs() throws Exception {
    byte[] bytes = new byte[300_000];
    new java.util.Random(7).nextBytes(bytes);
    try (NodeHarness h = Nodes.of(FtpPut.class, server.trusting(), cfg("path", "/bin/{{payload.n}}.dat", "attachment", "blob"))) {
      Files.createDirectories(server.home.resolve("bin"));
      h.send(h.message("{\"n\":\"one\"}").withAttachment("blob", "application/octet-stream", bytes));
      var out = h.next("out", Duration.ofSeconds(20));
      assertThat(out.payload().path("size").asLong()).isEqualTo(300_000);
    }
    assertThat(Files.readAllBytes(server.home.resolve("bin/one.dat"))).isEqualTo(bytes);
  }

  @Test
  void aNamedAttachmentThatIsNotThereIsAnError() throws Exception {
    try (NodeHarness h = Nodes.of(FtpPut.class, server.trusting(), cfg("path", "/x.txt", "attachment", "missing"))) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("no attachment named missing");
    }
  }

  @Test
  void createNewIsRefusedWhenTheFileIsThereAndLeavesItAlone() throws Exception {
    Files.writeString(server.home.resolve("taken.txt"), "mine");
    try (NodeHarness h = Nodes.of(FtpPut.class, server.trusting(), cfg("path", "/taken.txt", "mode", "create-new"))) {
      h.send("\"yours\"");
      assertThat(h.nextError().error().what()).contains("/taken.txt exists already").contains("create-new");
    }
    assertThat(read("taken.txt")).isEqualTo("mine");
    noTempFiles();
  }

  @Test
  void createNewWritesAFileThatIsNotThere() throws Exception {
    try (NodeHarness h = Nodes.of(FtpPut.class, server.trusting(), cfg("path", "/fresh.txt", "mode", "create-new"))) {
      h.send("\"fresh\"");
      h.next("out", Duration.ofSeconds(20));
    }
    assertThat(read("fresh.txt")).isEqualTo("fresh");
    noTempFiles();
  }

  @Test
  void appendAddsToTheEnd() throws Exception {
    Files.writeString(server.home.resolve("log.txt"), "one\n");
    try (NodeHarness h = Nodes.of(FtpPut.class, server.trusting(), cfg("path", "/log.txt", "mode", "append"))) {
      h.send("\"two\\n\"");
      h.next("out", Duration.ofSeconds(20));
    }
    assertThat(read("log.txt")).isEqualTo("one\ntwo\n");
  }

  @Test
  void textInAnotherEncodingAndAJsonValueAreWrittenAsAsked() throws Exception {
    try (NodeHarness h = Nodes.of(FtpPut.class, server.trusting(), cfg("path", "/enc.txt", "encoding", "ISO-8859-1", "content", "payload.t"))) {
      h.send("{\"t\":\"café\"}");
      h.next("out", Duration.ofSeconds(20));
    }
    assertThat(Files.readAllBytes(server.home.resolve("enc.txt"))).isEqualTo("café".getBytes(StandardCharsets.ISO_8859_1));
    try (NodeHarness h = Nodes.of(FtpPut.class, server.trusting(), cfg("path", "/obj.json", "content", "payload.o"))) {
      h.send("{\"o\":{\"a\":1}}");
      h.next("out", Duration.ofSeconds(20));
    }
    assertThat(read("obj.json")).isEqualTo("{\"a\":1}");
  }

  @Test
  void aFolderThatIsNotThereIsRefusedInWordsAndNothingIsLeft() throws Exception {
    try (NodeHarness h = Nodes.of(FtpPut.class, server.trusting(), cfg("path", "/no/such/folder/f.txt"))) {
      h.send("\"x\"");
      String what = h.nextError().error().what();
      assertThat(what).contains("Writing").contains("the server answered 5");
    }
    noTempFiles();
  }

  @Test
  void simulateChangesNothingAndSaysWhatItWouldDo() throws Exception {
    Files.writeString(server.home.resolve("keep.txt"), "kept");
    try (NodeHarness h = NodeHarness.of(FtpPut.class).service("srv", server.trusting()).config(cfg("service", "srv", "path", "/keep.txt")).simulating(true).start()) {
      h.send("\"replacement\"");
      var out = h.next("out", Duration.ofSeconds(20));
      assertThat(out.payload().path("simulated").asBoolean()).isTrue();
      assertThat(out.payload().path("size").asLong()).isEqualTo(11);
      assertThat(h.logLines().toString()).contains("Simulated: would put 11 bytes as /keep.txt (replace)").contains("nothing was sent");
    }
    assertThat(read("keep.txt")).isEqualTo("kept");
    noTempFiles();
  }
}
