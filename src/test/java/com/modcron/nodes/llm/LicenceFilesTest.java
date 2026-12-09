// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * The licence and notice travel in the jar (META-INF/LICENSE and META-INF/NOTICE, from the build's
 * resources); the kit bundled in it has the same licence and holder, as NOTICE says.
 */
class LicenceFilesTest {
  /** From the plugin's own build output, which the jar is packed from (not another jar's). */
  static String resource(String name) throws IOException {
    java.nio.file.Path root;
    try {
      root = java.nio.file.Path.of(LicenceFilesTest.class.getProtectionDomain().getCodeSource().getLocation().toURI())
          .resolveSibling("classes");
    } catch (java.net.URISyntaxException e) {
      throw new IOException(e);
    }
    java.nio.file.Path f = root.resolve(name);
    assertThat(f).as(name + " goes into the jar").exists();
    return java.nio.file.Files.readString(f, StandardCharsets.UTF_8);
  }

  @Test
  void theLicenceAndTheNoticeAreInTheJar() throws IOException {
    assertThat(resource("META-INF/LICENSE")).contains("Apache License").contains("Version 2.0");
    assertThat(resource("META-INF/NOTICE"))
        .contains("Copyright 2026 Luumo Factory Limited")
        .contains("Modcron plugin kit")
        .contains("Apache License 2.0");
  }
}
