// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;

/**
 * The plugin jar as built (after package, so on {@code mvn verify}): it carries this plugin's own
 * LICENSE and NOTICE and the bundled libraries' licence texts (Apache Commons Net's, with its
 * NOTICE), its descriptor and the Node API version, and holds the libraries only under their
 * relocated packages.
 */
class JarIT {
  @Test
  void theJarCarriesItsLicencesDescriptorAndOnlyRelocatedLibraries() throws Exception {
    Path jar = Path.of(System.getProperty("plugin.jar"));
    assertThat(jar).exists();
    try (JarFile j = new JarFile(jar.toFile())) {
      List<String> names = j.stream().map(e -> e.getName()).toList();
      assertThat(names).contains("META-INF/LICENSE", "META-INF/NOTICE");
      try (var licences = Files.list(Path.of("LICENSES"))) {
        for (Path l : licences.toList()) {
          assertThat(names).contains("META-INF/LICENSES/" + l.getFileName());
        }
      }
      assertThat(names).contains("META-INF/LICENSES/Apache-Commons-Net-Apache-2.0.txt");
      String commons = new String(j.getInputStream(j.getEntry("META-INF/LICENSES/Apache-Commons-Net-Apache-2.0.txt")).readAllBytes(), StandardCharsets.UTF_8);
      assertThat(commons).contains("Apache License").contains("Version 2.0").contains("This product includes software developed at").contains("The Apache Software Foundation");
      // this plugin's own texts, not a library's; and the library's NOTICE passed on in ours
      String notice = new String(j.getInputStream(j.getEntry("META-INF/NOTICE")).readAllBytes(), StandardCharsets.UTF_8);
      assertThat(notice).isEqualTo(Files.readString(Path.of("NOTICE")));
      assertThat(notice).contains("Apache Commons Net").contains("This product includes software developed at The Apache Software Foundation");
      String licence = new String(j.getInputStream(j.getEntry("META-INF/LICENSE")).readAllBytes(), StandardCharsets.UTF_8);
      assertThat(licence).isEqualTo(Files.readString(Path.of("LICENSE")));
      var m = j.getManifest().getMainAttributes();
      assertThat(m.getValue("Modcron-Plugin-Id")).isEqualTo("modcron-nodes-ftp");
      assertThat(m.getValue("Modcron-Plugin-Repository")).isEqualTo("modcron/modcron-nodes-ftp");
      assertThat(m.getValue("Modcron-Node-API-Version")).as("written by the processor, not the manifest").isNull();
      assertThat(names).contains("META-INF/modcron/node-types", "META-INF/modcron/node-api-version");
      // the libraries are in the jar, and only under moved names
      assertThat(names).contains("com/modcron/nodes/ftp/shaded/net/ftp/FTPClient.class", "com/modcron/nodes/ftp/shaded/net/ftp/FTPSClient.class", "com/modcron/nodes/ftp/kit/PollingTrigger.class");
      assertThat(names)
          .filteredOn(n -> n.endsWith(".class"))
          .allMatch(n -> n.startsWith("com/modcron/nodes/ftp/"));
      assertThat(names).noneMatch(n -> n.startsWith("org/apache/commons/"));
      assertThat(names).contains("META-INF/LICENSES/Apache-Commons-IO-Apache-2.0.txt", "com/modcron/nodes/ftp/shaded/io/IOUtils.class");
      assertThat(names).noneMatch(n -> n.endsWith("module-info.class"));
      String index = new String(j.getInputStream(j.getEntry("META-INF/modcron/node-types")).readAllBytes(), StandardCharsets.UTF_8);
      for (String t : List.of("FtpGet", "FtpPut", "FtpList", "FtpDeleteRename", "FtpIn", "FtpService")) {
        assertThat(index).contains("com.modcron.nodes.ftp." + t);
      }
      assertThat(jar.toFile().length()).as("jar size").isLessThan(2L << 20);
    }
  }

  @Test
  void theJarsFtpClassesReallyWorkUnderTheirMovedNames() throws Exception {
    Path jar = Path.of(System.getProperty("plugin.jar"));
    try (var cl = new java.net.URLClassLoader(new java.net.URL[] {jar.toUri().toURL()}, JarIT.class.getClassLoader())) {
      Class<?> c = cl.loadClass("com.modcron.nodes.ftp.shaded.net.ftp.FTPClient");
      Object client = c.getDeclaredConstructor().newInstance();
      assertThat(client).isNotNull();
      assertThat(c.getPackageName()).isEqualTo("com.modcron.nodes.ftp.shaded.net.ftp");
    }
  }

  /** No class of the jar may name a library package that is not in the jar: the server provides only the Node API, Jackson and the JDK. */
  @Test
  void noClassNamesALibraryThatIsNotInTheJar() throws Exception {
    Path jar = Path.of(System.getProperty("plugin.jar"));
    try (JarFile j = new JarFile(jar.toFile())) {
      var outside = java.util.regex.Pattern.compile("(org/apache/commons|org/apache/ftpserver|org/apache/mina|org/slf4j)/[A-Za-z0-9_/$]+");
      for (var e : j.stream().filter(x -> x.getName().endsWith(".class")).toList()) {
        String text = new String(j.getInputStream(e).readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1);
        var m = outside.matcher(text);
        assertThat(m.find()).as(e.getName() + " names " + (m.hitEnd() ? "" : m.group())).isFalse();
      }
    }
  }

  /** The shaded FTP client runs with the JDK alone behind it: connects, signs in and lists on a stand-in server. */
  @Test
  void theShadedClientRunsWithNothingButTheJdkBehindIt() throws Exception {
    Path jar = Path.of(System.getProperty("plugin.jar"));
    try (TestServer s = new TestServer(Settings.PLAIN);
        var cl = new java.net.URLClassLoader(new java.net.URL[] {jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
      Files.writeString(s.home.resolve("x.txt"), "x");
      Class<?> c = cl.loadClass("com.modcron.nodes.ftp.shaded.net.ftp.FTPClient");
      Object ftp = c.getDeclaredConstructor().newInstance();
      c.getMethod("connect", String.class, int.class).invoke(ftp, "127.0.0.1", s.port);
      assertThat(c.getMethod("login", String.class, String.class).invoke(ftp, TestServer.USER, TestServer.PASSWORD)).isEqualTo(true);
      c.getMethod("enterLocalPassiveMode").invoke(ftp);
      Object[] files = (Object[]) c.getMethod("listFiles").invoke(ftp);
      assertThat(files).hasSize(1);
      c.getMethod("disconnect").invoke(ftp);
    }
  }

  /**
   * The plugin's own classes from the built jar, in a loader whose parent offers only the JDK, the
   * Node API and Jackson (what a server gives): connect, sign in, list and read a file over FTPS.
   */
  @Test
  void theBuiltJarGetsAFileWithOnlyTheJdkTheNodeApiAndJacksonBehindIt() throws Exception {
    Path jar = Path.of(System.getProperty("plugin.jar"));
    ClassLoader host =
        new ClassLoader(ClassLoader.getPlatformClassLoader()) {
          @Override
          protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("com.modcron.node.") || name.startsWith("tools.jackson.")) {
              return JarIT.class.getClassLoader().loadClass(name);
            }
            return super.loadClass(name, resolve);
          }
        };
    try (TestServer s = new TestServer(Settings.EXPLICIT);
        var cl = new java.net.URLClassLoader(new java.net.URL[] {jar.toUri().toURL()}, host)) {
      Files.writeString(s.home.resolve("got.txt"), "from the jar");
      Class<?> service = cl.loadClass("com.modcron.nodes.ftp.FtpService");
      Object svc = service.getDeclaredConstructors()[0].newInstance("127.0.0.1", s.port, TestServer.USER, TestServer.PASSWORD, Settings.EXPLICIT, 5, 20, null, s.fingerprint);
      Class<?> settings = cl.loadClass("com.modcron.nodes.ftp.Settings");
      Class<?> session = cl.loadClass("com.modcron.nodes.ftp.Session");
      var of = settings.getDeclaredMethod("of", service);
      of.setAccessible(true);
      var open = session.getDeclaredMethod("open", settings);
      open.setAccessible(true);
      Object ses = open.invoke(null, of.invoke(null, svc));
      try {
        var list = session.getDeclaredMethod("list", String.class, int.class);
        list.setAccessible(true);
        assertThat((java.util.List<?>) list.invoke(ses, "/", 100)).hasSize(1);
        var retrieve = session.getDeclaredMethod("retrieve", String.class);
        retrieve.setAccessible(true);
        try (var in = (java.io.InputStream) retrieve.invoke(ses, "/got.txt")) {
          assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("from the jar");
        }
      } finally {
        var close = session.getDeclaredMethod("kill");
        close.setAccessible(true);
        close.invoke(ses);
      }
    }
  }
}
