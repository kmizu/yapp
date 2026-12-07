package com.github.kmizu.yapp.translator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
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

  @Test
  public void iniPreservesSectionsSettingsAndDuplicateKeys() throws Exception {
    check("IniParser",
        accepts("", List.of()),
        accepts("  # comment\r\n\r\n [server] \r\nport = 8080  \r\nname=東京", List.of(
            List.of("section", "server"), List.of("setting", "port", "8080"),
            List.of("setting", "name", "東京"))),
        accepts("key=\nkey=a=b\n; comment\n \t", List.of(
            List.of("setting", "key", ""), List.of("setting", "key", "a=b"))),
        accepts("[a]\nx=1\n[b]\nx=2\n", List.of(
            List.of("section", "a"), List.of("setting", "x", "1"),
            List.of("section", "b"), List.of("setting", "x", "2"))),
        rejects("[broken\nx=1"), rejects("=missing-key"), rejects("[a] trailing"),
        rejects("key\rvalue=1"));
  }

  @Test
  public void httpRequestLinePreservesMethodTargetAndVersion() throws Exception {
    check("HttpRequestLineParser",
        accepts("GET / HTTP/1.1\r\n", List.of("request", "GET", "/", "HTTP/1.1")),
        accepts("GET /search?q=a%20b&x=1 HTTP/1.1\r\n",
            List.of("request", "GET", "/search?q=a%20b&x=1", "HTTP/1.1")),
        accepts("PROPFIND /a-b HTTP/1.0\r\n", List.of("request", "PROPFIND", "/a-b", "HTTP/1.0")),
        accepts("M-SEARCH / HTTP/1.1\r\n", List.of("request", "M-SEARCH", "/", "HTTP/1.1")),
        rejects("GET /bad%2 HTTP/1.1\r\n"), rejects("GET /#fragment HTTP/1.1\r\n"),
        rejects("GET / HTTP/2.0\r\n"), rejects("GET / HTTP/1.1\n"),
        rejects("GET  / HTTP/1.1\r\n"), rejects("GET / HTTP/1.1\r\nHost: example\r\n"));
  }

  @Test
  public void urlQueryPreservesOrderPresenceAndRawEscapes() throws Exception {
    check("UrlQueryParser",
        accepts("", List.of()),
        accepts("mode&empty=&tag=red&tag=blue", List.of(
            List.of("mode", Optional.empty()), List.of("empty", Optional.of("")),
            List.of("tag", Optional.of("red")), List.of("tag", Optional.of("blue")))),
        accepts("q=%E6%9D%B1+city&x=%26%3d", List.of(
            List.of("q", Optional.of("%E6%9D%B1+city")), List.of("x", Optional.of("%26%3d")))),
        rejects("x=%"), rejects("x=%G1"), rejects("a=1&"), rejects("=missing"), rejects("a&&b"));
  }

  @Test
  public void imperativeProgramsPreserveNestedControlFlowAndPrecedence() throws Exception {
    Object name = List.of("name", "x");
    Object one = List.of("integer", "1");
    Object two = List.of("integer", "2");
    Object three = List.of("integer", "3");
    Object ret = List.of("return", name);
    Object decrement = List.of("assign", "x", List.of("-", name, one));
    Object body = List.of("block", List.of(decrement));
    Object condition = List.of("<", name, three);
    check("ImperativeAstParser",
        accepts("// empty\n", List.of("program", List.of())),
        accepts("let x = 1 + 2 * 3; return x;", List.of("program", List.of(
            List.of("let", "x", List.of("+", one, List.of("*", two, three))), ret))),
        accepts("while (x < 3) { x = x - 1; }", List.of("program", List.of(
            List.of("while", condition, body)))),
        accepts("if (x < 3) { x = x - 1; } else { return x; }", List.of("program", List.of(
            List.of("if", condition, body, Optional.of(List.of("block", List.of(ret))))))),
        accepts("if (x < 3) { while (x < 3) { x = x - 1; } }", List.of("program", List.of(
            List.of("if", condition, List.of("block", List.of(List.of("while", condition, body))),
                Optional.empty())))),
        accepts("letdown = (1 + 2) * 3; // identifier, not a keyword", List.of("program", List.of(
            List.of("assign", "letdown", List.of("*", List.of("+", one, two), three))))),
        rejects("let if = 1;"), rejects("if (x) { return x;"),
        rejects("while (x) return x;"), rejects("x = 1 +;"), rejects("return 1; trailing"));
  }

  @Test
  public void sqlPreservesProjectionsBooleanPrecedenceAndEscapedStrings() throws Exception {
    Object id = List.of("column", "id");
    Object one = List.of("integer", "1");
    Object two = List.of("integer", "2");
    Object equality = List.of("=", id, one);
    Object comparison = List.of(">=", id, two);
    Object stringTest = List.of("=", List.of("column", "name"), List.of("string", "O'Brien"));
    check("SqlSelectAstParser",
        accepts("SeLeCt * FrOm accounts", List.of("select", List.of("*"), "accounts",
            Optional.empty(), Optional.empty(), Optional.empty())),
        accepts("SELECT id, name FROM accounts WHERE id = 1 OR id >= 2 AND name = 'O''Brien' "
                + "ORDER BY id DESC LIMIT 10;", List.of("select", List.of("id", "name"), "accounts",
            Optional.of(List.of("or", equality, List.of("and", comparison, stringTest))),
            Optional.of(List.of("id", "desc")), Optional.of("10"))),
        accepts("select id from accounts where (id = 1 OR id >= 2) AND name = 'O''Brien'",
            List.of("select", List.of("id"), "accounts",
                Optional.of(List.of("and", List.of("or", equality, comparison), stringTest)),
                Optional.empty(), Optional.empty())),
        accepts("-- report\nselect order_id from accounts order by order_id;", List.of(
            "select", List.of("order_id"), "accounts", Optional.empty(),
            Optional.of(List.of("order_id", "asc")), Optional.empty())),
        rejects("selectx * from accounts"), rejects("select id, from accounts"),
        rejects("select * from accounts where id >="),
        rejects("select * from accounts where name = 'open"),
        rejects("select * from accounts order id"),
        rejects("select * from accounts; select * from other"));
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
