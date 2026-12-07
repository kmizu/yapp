package com.github.kmizu.yapp.translator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.tools.ToolProvider;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.github.kmizu.yapp.runtime.AbstractPackratParser;
import com.github.kmizu.yapp.runtime.Result;
import com.github.kmizu.yapp.tools.YappMain;

public class GrammarCorpusTest {
  private record Sample(String input, boolean accepted, Object tree) {}
  private record Mode(String name, String option) {}

  private static final List<Mode> MODES = List.of(
      new Mode("Baseline", null), new Mode("Prefix", "--auto-cut-prefix"),
      new Mode("LLStar", "--auto-cut-llstar"), new Mode("Failure", "--auto-cut-failure"));

  @Rule public final TemporaryFolder temporary = new TemporaryFolder();

  @Test
  public void arithmeticPreservesPrecedenceAndAssociativity() throws Exception {
    check("ArithmeticAstParser",
        accepts("2+3*4", List.of("+", number("2"), List.of("*", number("3"), number("4")))),
        accepts("(2+3)*4", List.of("*", List.of("+", number("2"), number("3")), number("4"))),
        accepts(" 12 + 3 + 4 ", List.of("+", List.of("+", number("12"), number("3")), number("4"))),
        accepts("1234567890", number("1234567890")),
        rejects("2+"), rejects("(2*3"), rejects("2**3"), rejects("2 3"), rejects(""));
  }

  @Test
  public void existingExpressionExamplePreservesComputedValues() throws Exception {
    check("ExpressionParser",
        accepts("2 + 3 * 4;", 14), accepts("(2 + 3)*4;", 20),
        accepts("8-3-2;", 7), accepts("12345;", 12345),
        rejects("2+;"), rejects("(2*3;"), rejects(""));
  }

  @Test
  public void commandsPreserveKeywordFallbackAndQuotedText() throws Exception {
    check("CommandAstParser",
        accepts("let foo = \"bar\"", List.of("let", "foo", "bar")),
        accepts("print \"日本語, x\"", List.of("print", "日本語, x")),
        accepts("print \"\"", List.of("print", "")),
        accepts("let", List.of("name", "let")), accepts("letter ", List.of("name", "letter")),
        accepts("printer", List.of("name", "printer")),
        rejects("let foo ="), rejects("print \"unterminated"), rejects("print \"a\" rest"),
        rejects("print \"a\nb\""));
  }

  @Test
  public void sExpressionsPreserveNestedAndEmptyLists() throws Exception {
    check("SExpressionAstParser",
        accepts(":root", List.of("symbol", "root")), accepts("()", List.of("list", List.of())),
        accepts("( :a (:b ()) )", List.of("list", List.of(
            List.of("symbol", "a"),
            List.of("list", List.of(List.of("symbol", "b"), List.of("list", List.of())))))),
        accepts("(".repeat(64) + ")".repeat(64), nestedEmpty(64)),
        rejects("(:a"), rejects("(:)"), rejects("(:a))"), rejects("()()"), rejects(""));
  }

  @Test
  public void csvPreservesQuotingAndRecordBoundaries() throws Exception {
    check("CsvRecognizer",
        accepts("", null), accepts("a,b,\r\nc,d\r\n", null),
        accepts("\"a,b\",\"say \"\"hi\"\"\"\n", null),
        accepts("\"first\nsecond\",日本語", null), accepts(",a,,", null),
        rejects("\"open"), rejects("\"closed\"x"), rejects("a\"b"), rejects("a\rb"));
  }

  private void check(String name, Sample... samples) throws Exception {
    Path grammar = Path.of("example", name + ".ypp");
    Path output = temporary.newFolder().toPath();
    Path runtimeClasses = Path.of(AbstractPackratParser.class.getProtectionDomain()
        .getCodeSource().getLocation().toURI());
    List<String> javacArgs = new ArrayList<>(List.of("-classpath", runtimeClasses.toString(),
        "-d", output.toString()));
    for (Mode mode : MODES) {
      List<String> args = new ArrayList<>(List.of("--pre", mode.name()));
      if (mode.option() != null) args.add(mode.option());
      args.addAll(List.of(grammar.toString(), output.toString()));
      assertTrue(name + " " + mode.name(), new YappMain(args.toArray(String[]::new)).generate());
      javacArgs.add(output.resolve(mode.name() + name + ".java").toString());
    }
    var compiler = ToolProvider.getSystemJavaCompiler();
    assertNotNull(compiler);
    assertEquals(0, compiler.run(null, null, null, javacArgs.toArray(String[]::new)));

    try (URLClassLoader loader = new URLClassLoader(new URL[] {output.toUri().toURL()},
        getClass().getClassLoader())) {
      for (Mode mode : MODES) {
        var parser = loader.loadClass(mode.name() + name).getConstructor(String.class);
        for (Sample sample : samples) {
          String label = name + " " + mode.name() + " input=" + sample.input();
          Result<?> result = ((AbstractPackratParser<?>) parser.newInstance(sample.input())).parse();
          assertEquals(label, sample.accepted(), result.isNotFailure());
          if (sample.accepted()) {
            assertEquals(label, sample.input().length(), result.getPos());
            assertEquals(label, sample.tree(), result.getValue());
          }
        }
      }
    }
  }

  private static Sample accepts(String input, Object tree) {
    return new Sample(input, true, tree);
  }

  private static Sample rejects(String input) {
    return new Sample(input, false, null);
  }

  private static List<Object> number(String number) {
    return List.of("number", number);
  }

  private static List<Object> nestedEmpty(int depth) {
    return depth == 1 ? List.of("list", List.of()) : List.of("list", List.of(nestedEmpty(depth - 1)));
  }
}
