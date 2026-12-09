// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import static com.modcron.nodes.ftp.Nodes.cfg;
import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.testing.NodeHarness;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** FTP Get into an attachment, and its refusals in words; simulate reads. */
class GetTest {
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
  void putsTheFileInAnAttachmentNamedAsAsked() throws Exception {
    Files.writeString(server.home.resolve("report.csv"), "a,b\n1,2\n");
    try (NodeHarness h = Nodes.of(FtpGet.class, server.trusting(), cfg("path", "/report.csv", "attachment", "data.csv"))) {
      h.send("{}");
      var out = h.next("out", Duration.ofSeconds(20));
      assertThat(out.payload().path("size").asLong()).isEqualTo(8);
      assertThat(out.payload().path("path").asString()).isEqualTo("/report.csv");
      assertThat(out.payload().path("attachment").asString()).isEqualTo("data.csv");
      assertThat(out.payload().path("modified").asString()).isNotEmpty();
      assertThat(new String(out.attachments().get("data.csv").copyBytes(), StandardCharsets.UTF_8)).isEqualTo("a,b\n1,2\n");
    }
  }

  @Test
  void aTemplatePathTakesTheNameFromTheMessageAndTheResultGoesWhereAsked() throws Exception {
    Files.writeString(server.home.resolve("t1.txt"), "one");
    try (NodeHarness h = Nodes.of(FtpGet.class, server.trusting(), cfg("path", "/{{payload.name}}", "resultPath", "payload.got"))) {
      h.send("{\"name\":\"t1.txt\"}");
      var out = h.next("out", Duration.ofSeconds(20));
      assertThat(out.payload().path("name").asString()).isEqualTo("t1.txt");
      assertThat(out.payload().path("got").path("size").asLong()).isEqualTo(3);
      assertThat(out.attachments()).containsKey("t1.txt");
    }
  }

  @Test
  void anEmptyFileIsAnEmptyAttachment() throws Exception {
    Files.writeString(server.home.resolve("empty.bin"), "");
    try (NodeHarness h = Nodes.of(FtpGet.class, server.trusting(), cfg("path", "/empty.bin"))) {
      h.send("{}");
      var out = h.next("out", Duration.ofSeconds(20));
      assertThat(out.payload().path("size").asLong()).isZero();
      assertThat(out.attachments().get("empty.bin").size()).isZero();
    }
  }

  @Test
  void aFileOverTheSizeLimitIsRefusedBeforeAnythingIsRead() throws Exception {
    Files.write(server.home.resolve("big.bin"), new byte[2 * 1024 * 1024 + 1]);
    try (NodeHarness h = Nodes.of(FtpGet.class, server.trusting(), cfg("path", "/big.bin", "sizeLimitMib", 2))) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("/big.bin is 2097153 bytes").contains("more than the size limit of 2 MiB").contains("nothing was read").contains("read it as a stream");
    }
  }

  @Test
  void aMissingFileAndAFolderAreErrorsInWords() throws Exception {
    Files.createDirectories(server.home.resolve("sub"));
    try (NodeHarness h = Nodes.of(FtpGet.class, server.trusting(), cfg("path", "/nope.txt"))) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("/nope.txt is not there");
    }
    try (NodeHarness h = Nodes.of(FtpGet.class, server.trusting(), cfg("path", "/sub"))) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("/sub is a folder");
    }
  }

  @Test
  void aPathWithALineBreakIsRefusedAndNothingIsSent() throws Exception {
    try (NodeHarness h = Nodes.of(FtpGet.class, server.trusting(), cfg("path", "{{payload.p}}"))) {
      h.send("{\"p\":\"/a.txt\\r\\nDELE /b.txt\"}");
      assertThat(h.nextError().error().what()).contains("control character").contains("nothing was sent");
    }
  }

  @Test
  void aWrongPasswordIsRefusedInWordsWithoutThePassword() throws Exception {
    try (NodeHarness h = Nodes.of(FtpGet.class, server.service("not-the-pw-77", server.fingerprint), cfg("path", "/a.txt"))) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("refused the sign-in as 'alice'").contains("530");
      assertThat(what).doesNotContain("not-the-pw-77");
    }
  }

  @Test
  void simulateReadsTheDetailsAndTheFirstBytesAndDeliversNoAttachment() throws Exception {
    Files.writeString(server.home.resolve("peek.txt"), "x".repeat(1000));
    try (NodeHarness h = NodeHarness.of(FtpGet.class).service("srv", server.trusting()).config(cfg("service", "srv", "path", "/peek.txt")).simulating(true).start()) {
      h.send("{}");
      var out = h.next("out", Duration.ofSeconds(20));
      assertThat(out.payload().path("simulated").asBoolean()).isTrue();
      assertThat(out.payload().path("size").asLong()).isEqualTo(1000);
      assertThat(out.payload().path("start").asString()).hasSize(200);
      assertThat(out.attachments()).isEmpty();
      assertThat(h.logLines().toString()).contains("Simulated: would get /peek.txt (1000 bytes)");
    }
  }
}
