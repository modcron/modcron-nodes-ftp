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

/** FTP Delete/Rename: both operations, the missing and the taken, and simulate (which changes nothing). */
class DeleteRenameTest {
  static TestServer server;

  @BeforeAll
  static void up() throws Exception {
    server = new TestServer(Settings.EXPLICIT);
  }

  @AfterAll
  static void down() {
    server.close();
  }

  @Test
  void deletesAFileAndAnEmptyFolder() throws Exception {
    Files.writeString(server.home.resolve("d1.txt"), "x");
    Files.createDirectories(server.home.resolve("d1dir"));
    for (String p : new String[] {"/d1.txt", "/d1dir"}) {
      try (NodeHarness h = Nodes.of(FtpDeleteRename.class, server.trusting(), cfg("operation", "delete", "path", p))) {
        h.send("{}");
        var out = h.next("out", Duration.ofSeconds(20)).payload();
        assertThat(out.path("deleted").asBoolean()).as(p).isTrue();
        assertThat(out.path("path").asString()).isEqualTo(p);
      }
    }
    assertThat(server.home.resolve("d1.txt")).doesNotExist();
    assertThat(server.home.resolve("d1dir")).doesNotExist();
  }

  @Test
  void aMissingPathIsAnErrorUnlessMissingIsFine() throws Exception {
    try (NodeHarness h = Nodes.of(FtpDeleteRename.class, server.trusting(), cfg("path", "/gone.txt"))) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("/gone.txt is not there").contains("nothing was deleted");
    }
    try (NodeHarness h = Nodes.of(FtpDeleteRename.class, server.trusting(), cfg("path", "/gone.txt", "missingIsFine", true))) {
      h.send("{}");
      assertThat(h.next("out", Duration.ofSeconds(20)).payload().path("deleted").asBoolean()).isFalse();
    }
  }

  @Test
  void aFolderThatIsNotEmptyIsRefusedInWords() throws Exception {
    Files.createDirectories(server.home.resolve("full"));
    Files.writeString(server.home.resolve("full/x"), "x");
    try (NodeHarness h = Nodes.of(FtpDeleteRename.class, server.trusting(), cfg("path", "/full"))) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("Deleting /full").contains("the server answered");
    }
    assertThat(server.home.resolve("full/x")).exists();
  }

  @Test
  void renamesAndMoves() throws Exception {
    Files.writeString(server.home.resolve("r1.txt"), "r");
    Files.createDirectories(server.home.resolve("moved"));
    try (NodeHarness h = Nodes.of(FtpDeleteRename.class, server.trusting(), cfg("operation", "rename", "path", "/r1.txt", "to", "/moved/{{payload.n}}"))) {
      h.send("{\"n\":\"r2.txt\"}");
      var out = h.next("out", Duration.ofSeconds(20)).payload();
      assertThat(out.path("renamed").asBoolean()).isTrue();
      assertThat(out.path("to").asString()).isEqualTo("/moved/r2.txt");
    }
    assertThat(server.home.resolve("r1.txt")).doesNotExist();
    assertThat(server.home.resolve("moved/r2.txt")).hasContent("r");
  }

  @Test
  void aRenameOntoAFileThatIsThereIsRefusedAndTouchesNothing() throws Exception {
    Files.writeString(server.home.resolve("src.txt"), "src");
    Files.writeString(server.home.resolve("dst.txt"), "dst");
    try (NodeHarness h = Nodes.of(FtpDeleteRename.class, server.trusting(), cfg("operation", "rename", "path", "/src.txt", "to", "/dst.txt"))) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("/dst.txt exists already").contains("nothing was renamed");
    }
    assertThat(server.home.resolve("src.txt")).hasContent("src");
    assertThat(server.home.resolve("dst.txt")).hasContent("dst");
  }

  @Test
  void aMissingSourceIsAnErrorUnlessMissingIsFine() throws Exception {
    try (NodeHarness h = Nodes.of(FtpDeleteRename.class, server.trusting(), cfg("operation", "rename", "path", "/nope", "to", "/x"))) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("/nope is not there").contains("nothing was renamed");
    }
    try (NodeHarness h = Nodes.of(FtpDeleteRename.class, server.trusting(), cfg("operation", "rename", "path", "/nope", "to", "/x", "missingIsFine", true))) {
      h.send("{}");
      assertThat(h.next("out", Duration.ofSeconds(20)).payload().path("renamed").asBoolean()).isFalse();
    }
  }

  @Test
  void simulateChangesNothingAndSaysWhatItWouldDo() throws Exception {
    Files.writeString(server.home.resolve("sim.txt"), "s");
    try (NodeHarness h = NodeHarness.of(FtpDeleteRename.class).service("srv", server.trusting()).config(cfg("service", "srv", "operation", "delete", "path", "/sim.txt")).simulating(true).start()) {
      h.send("{}");
      var out = h.next("out", Duration.ofSeconds(20)).payload();
      assertThat(out.path("simulated").asBoolean()).isTrue();
      assertThat(h.logLines().toString()).contains("Simulated: would delete /sim.txt").contains("nothing was sent");
    }
    try (NodeHarness h = NodeHarness.of(FtpDeleteRename.class).service("srv", server.trusting()).config(cfg("service", "srv", "operation", "rename", "path", "/sim.txt", "to", "/sim2.txt")).simulating(true).start()) {
      h.send("{}");
      h.next("out", Duration.ofSeconds(20));
      assertThat(h.logLines().toString()).contains("Simulated: would rename /sim.txt to /sim2.txt");
    }
    assertThat(server.home.resolve("sim.txt")).exists();
    assertThat(server.home.resolve("sim2.txt")).doesNotExist();
  }
}
