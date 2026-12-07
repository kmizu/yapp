package com.github.kmizu.yapp;

import java.io.File;

import junit.framework.TestCase;

public abstract class AbstractYappTestCase extends TestCase {
  private static final File GRAMMAR_DIR = new File("benchmark", "grammar");

  protected static final String[] INPUT_FILES = {
    new File(GRAMMAR_DIR, "JavaRecognizer.ypp").getPath(),
    new File(GRAMMAR_DIR, "OptimizedJavaRecognizer.ypp").getPath(),
  };
}
