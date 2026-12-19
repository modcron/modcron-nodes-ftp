// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.NodeTypeInfo;
import java.io.InputStream;
import java.util.List;
import java.util.Properties;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** What the configuration window and bots see of the plugin's node types and its service type. */
class CatalogueTest {
  static final List<Class<?>> TYPES = List.of(FtpGet.class, FtpPut.class, FtpList.class, FtpDeleteRename.class, FtpIn.class);

  @Test
  void everyNodeTypeIsDescribedAndEveryFieldHasHelp() {
    List<NodeTypeInfo> types = load();
    assertThat(types).extracting(NodeTypeInfo::id).containsExactlyInAnyOrder("ftp-get", "ftp-put", "ftp-list", "ftp-delete-rename", "ftp-in");
    for (NodeTypeInfo t : types) {
      assertThat(t.description()).as(t.id()).isNotBlank();
      assertThat(t.icon()).as(t.id()).isNotBlank();
      assertThat(t.category()).as(t.id()).isEqualTo("files");
      assertThat(t.kind()).isEqualTo(t.id().equals("ftp-in") ? "trigger" : "processing");
      var service = t.fields().stream().filter(f -> f.name().equals("service")).findFirst().get();
      assertThat(service.kind()).isEqualTo("service");
      assertThat(service.required()).isTrue();
      for (var f : t.fields()) {
        assertThat(f.help()).as(t.id() + "." + f.name()).isNotBlank();
        assertThat(f.label()).as(t.id() + "." + f.name()).isNotBlank();
        if (f.templates()) {
          assertThat(f.help()).as(t.id() + "." + f.name() + " says {{path}}").contains("{{path}}");
        }
        if (f.showWhen() != null && !f.showWhen().isEmpty()) {
          var m = Pattern.compile("([A-Za-z]+)(!?=)(.+)").matcher(f.showWhen());
          assertThat(m.matches()).as(t.id() + "." + f.name() + " " + f.showWhen()).isTrue();
          var other = t.fields().stream().filter(x -> x.name().equals(m.group(1))).findFirst();
          assertThat(other).as(t.id() + "." + f.name() + " names a field").isPresent();
          for (String v : m.group(3).split("\\|")) {
            if (other.get().kind().equals("boolean")) {
              assertThat(v).as(t.id() + "." + f.name()).isIn("true", "false");
            } else {
              assertThat(other.get().options()).as(t.id() + "." + f.name() + " " + v).contains(v);
            }
          }
        }
      }
    }
  }

  @Test
  void theProcessingNodesAreSimulateSafeAndTheStreamsAreWhereTheyShouldBe() {
    List<NodeTypeInfo> types = load();
    for (NodeTypeInfo t : types) {
      if (t.kind().equals("processing")) assertThat(t.simulateSafe()).as(t.id()).isTrue();
    }
    NodeTypeInfo get = types.stream().filter(t -> t.id().equals("ftp-get")).findFirst().get();
    NodeTypeInfo put = types.stream().filter(t -> t.id().equals("ftp-put")).findFirst().get();
    assertThat(get.streamOutputs()).containsExactly("stream");
    assertThat(get.streamInputs()).isEmpty();
    assertThat(put.streamInputs()).containsExactly("body");
    // what each says of simulate
    assertThat(types.stream().filter(t -> t.id().equals("ftp-list")).findFirst().get().description()).contains("simulated run lists");
    assertThat(put.description()).contains("simulated run sends nothing");
    assertThat(get.description()).contains("simulated run reads");
    assertThat(types.stream().filter(t -> t.id().equals("ftp-delete-rename")).findFirst().get().description()).contains("simulated run changes nothing");
  }

  @Test
  void neverResendingIsInTheHelpOfEveryNodeThatChangesFiles() {
    for (NodeTypeInfo t : load()) {
      if (t.id().equals("ftp-put") || t.id().equals("ftp-delete-rename")) {
        assertThat(t.description()).as(t.id()).contains("may have been").contains("does not send it again");
      }
    }
  }

  @Test
  void ftpInTakesOutsideInputAndSaysWhatItSends() {
    assertThat(FtpIn.class.getAnnotation(com.modcron.node.NodeType.class).takesOutsideInput()).isTrue();
    NodeTypeInfo in = load().stream().filter(t -> t.id().equals("ftp-in")).findFirst().get();
    assertThat(in.description()).contains("A file is sent once, and none is skipped").contains("across a restart or an upgrade").contains("Triggered by hand");
  }

  @Test
  void theServiceTypeKeepsThePasswordSecretAndWarnsAboutPlainFtp() {
    Engine engine = Engine.builder().classPathNodeTypes(false).nodeTypes(FtpService.class).build();
    engine.start();
    try {
      var ftp = engine.monitor().serviceTypes().stream().filter(s -> s.id().equals("ftp-server")).findFirst().orElseThrow();
      assertThat(ftp.name()).isEqualTo("FTP server");
      assertThat(ftp.fields())
          .extracting("name")
          .containsExactly(
              "host", "port", "user", "password", "mode", "connectSeconds", "idleSeconds", "mostConnections", "trustedCertificate");
      for (var f : ftp.fields()) {
        assertThat(f.help()).as(f.name()).isNotBlank();
        assertThat(f.kind()).as(f.name()).isEqualTo(switch (f.name()) {
          case "password" -> "secret";
          case "mode" -> "select";
          case "port", "connectSeconds", "idleSeconds", "mostConnections" -> "number";
          default -> "text";
        });
      }
      var mode = ftp.fields().stream().filter(f -> f.name().equals("mode")).findFirst().get();
      assertThat(mode.options()).containsExactly("explicit FTPS", "implicit FTPS", "plain FTP");
      assertThat(mode.defaultValue().asString()).isEqualTo("explicit FTPS");
      assertThat(mode.help()).contains("plain FTP: no encryption at all").contains("password and every file travel readable");
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
  }

  @Test
  void theServiceRecordAndTheSettingsNeverPrintTheSecret() {
    FtpService s = new FtpService("h", 21, "u", "PW-SECRET-3", null, null, null, null, null);
    assertThat(s.toString()).doesNotContain("PW-SECRET-3");
    var settings = Settings.of(s);
    assertThat(settings.toString()).doesNotContain("PW-SECRET-3").isEqualTo("Settings[u@h:21, explicit FTPS]");
    assertThat(settings.need().key()).doesNotContain("PW-SECRET-3");
    assertThat(settings.need().what()).isEqualTo("ftp");
  }

  @Test
  void theDefaultPortFollowsTheMode() {
    assertThat(Settings.of(new FtpService("h", null, "u", "p", "implicit FTPS", null, null, null, null)).port()).isEqualTo(990);
    assertThat(Settings.of(new FtpService("h", null, "u", "p", "explicit FTPS", null, null, null, null)).port()).isEqualTo(21);
    assertThat(Settings.of(new FtpService("h", null, "u", "p", "plain FTP", null, null, null, null)).port()).isEqualTo(21);
    assertThat(Settings.of(new FtpService("h", 2121, "u", "p", null, null, null, null, null)).mode()).isEqualTo("explicit FTPS");
  }

  @Test
  void theJarRecordsTheNodeApi() throws Exception {
    java.nio.file.Path classes = java.nio.file.Path.of(FtpGet.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    String recorded = java.nio.file.Files.readString(classes.resolve("META-INF/modcron/node-api-version")).strip();
    Properties api = new Properties();
    try (InputStream in = com.modcron.node.NodeType.class.getResourceAsStream("/META-INF/modcron/node-api.properties")) {
      api.load(in);
    }
    String[] built = recorded.split("\\.");
    String[] here = api.getProperty("version").split("\\.");
    assertThat(built[0]).as("major").isEqualTo(here[0]);
    assertThat(Integer.parseInt(built[1])).as("minor").isLessThanOrEqualTo(Integer.parseInt(here[1]));
    String index = java.nio.file.Files.readString(classes.resolve("META-INF/modcron/node-types"));
    for (String t : List.of("FtpGet", "FtpPut", "FtpList", "FtpDeleteRename", "FtpIn", "FtpService")) {
      assertThat(index).contains("com.modcron.nodes.ftp." + t);
    }
  }

  static List<NodeTypeInfo> load() {
    Engine engine = Engine.builder().classPathNodeTypes(false).nodeTypes(TYPES.toArray(Class<?>[]::new)).nodeTypes(FtpService.class).build();
    engine.start();
    try {
      return engine.monitor().nodeTypes();
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
  }

  @Test
  void sizesAreSaidInMbAndKbNeverMibOrKib() {
    for (NodeTypeInfo t : load()) {
      org.assertj.core.api.Assertions.assertThat(String.valueOf(t.description()))
          .as(t.id())
          .doesNotContainPattern("[KMG]iB");
      unitsOf(t.id(), t.fields());
    }
  }

  private static void unitsOf(String where, java.util.List<com.modcron.engine.FieldInfo> fields) {
    if (fields == null) {
      return;
    }
    for (var f : fields) {
      org.assertj.core.api.Assertions.assertThat(f.label() + " / " + f.help())
          .as(where + "." + f.name())
          .doesNotContainPattern("[KMG]iB");
      unitsOf(where + "." + f.name(), f.fields());
    }
  }
}
