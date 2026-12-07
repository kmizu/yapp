package com.github.kmizu.yapp.tools;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;

import com.github.kmizu.yapp.AbstractYappTestCase;

public class YappMainTest extends AbstractYappTestCase {
  private Path outputDirectory;

  @Override
  protected void setUp() throws Exception {
    outputDirectory = Files.createTempDirectory("yapp-test-");
  }

  @Override
  protected void tearDown() throws Exception {
    try (DirectoryStream<Path> files = Files.newDirectoryStream(outputDirectory)) {
      for (Path file : files) {
        Files.delete(file);
      }
    }
    Files.delete(outputDirectory);
  }

  public void testGenerate() throws Exception {
    for (String grammar : INPUT_FILES) {
      assertTrue(new YappMain(grammar, outputDirectory.toString()).generate());
    }
  }
}
