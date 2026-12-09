// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import static com.modcron.nodes.ftp.Nodes.cfg;
import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.testing.NodeHarness;
import java.nio.file.Files;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** FTP List: entries, pattern, the limit, and simulate (which lists too). */
class ListTest {
  static TestServer server;

  @BeforeAll
  static void up() throws Exception {
    server = new TestServer(Settings.EXPLICIT);
    Files.createDirectories(server.home.resolve("lst/sub"));
    Files.writeString(server.home.resolve("lst/a.csv"), "12345");
    Files.writeString(server.home.resolve("lst/b.txt"), "");
    Files.writeString(server.home.resolve("lst/c.csv"), "xy");
  }

  @AfterAll
  static void down() {
    server.close();
  }

  @Test
  void listsNamesSizesTimesAndKinds() throws Exception {
    try (NodeHarness h = Nodes.of(FtpList.class, server.trusting(), cfg("path", "/lst"))) {
      h.send("{}");
      var list = h.next("out", Duration.ofSeconds(20)).payload();
      assertThat(list.size()).isEqualTo(4);
      for (var e : list) {
        switch (e.path("name").asString()) {
          case "a.csv" -> {
            assertThat(e.path("size").asLong()).isEqualTo(5);
            assertThat(e.path("kind").asString()).isEqualTo("file");
            assertThat(e.path("modified").asString()).startsWith("20");
          }
          case "sub" -> assertThat(e.path("kind").asString()).isEqualTo("folder");
          default -> assertThat(e.path("kind").asString()).isEqualTo("file");
        }
      }
    }
  }

  @Test
  void aPatternKeepsMatchingNames() throws Exception {
    try (NodeHarness h = Nodes.of(FtpList.class, server.trusting(), cfg("path", "/lst", "pattern", "*.csv"))) {
      h.send("{}");
      var list = h.next("out", Duration.ofSeconds(20)).payload();
      assertThat(list.size()).isEqualTo(2);
      assertThat(list.toString()).contains("a.csv").contains("c.csv").doesNotContain("b.txt");
    }
  }

  @Test
  void aServerThatRefusesTheListingIsAnErrorInWords() throws Exception {
    try (Stub stub = new Stub().on("MLSD", Stub.Do.REFUSE);
        NodeHarness h = Nodes.of(FtpList.class, stub.service(5), cfg("path", "/nowhere"))) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("Listing /nowhere").contains("the server answered 550 refused by the stub");
    }
  }

  @Test
  void aFolderThatIsNotThereGivesWhatTheServerSays() throws Exception {
    try (NodeHarness h = Nodes.of(FtpList.class, server.trusting(), cfg("path", "/nowhere"))) {
      h.send("{}");
      var out = h.next("out", Duration.ofSeconds(20));
      assertThat(out.payload()).isEmpty(); // this stand-in server lists a missing folder as empty
    }
  }

  @Test
  void aFolderOverTheLimitIsRefusedInWords() throws Exception {
    java.nio.file.Path big = server.home.resolve("many");
    Files.createDirectories(big);
    for (int i = 0; i <= FtpList.MAX_ENTRIES; i++) Files.createFile(big.resolve("f" + i));
    try (NodeHarness h = Nodes.of(FtpList.class, server.trusting(), cfg("path", "/many"))) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("/many has more than 10000 entries").contains("List a smaller folder");
      // the connection that was cut short is not reused: the next list works
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("more than 10000");
    }
  }

  @Test
  void simulateLists() throws Exception {
    try (NodeHarness h = NodeHarness.of(FtpList.class).service("srv", server.trusting()).config(cfg("service", "srv", "path", "/lst")).simulating(true).start()) {
      h.send("{}");
      assertThat(h.next("out", Duration.ofSeconds(20)).payload().size()).isEqualTo(4);
    }
  }
}
