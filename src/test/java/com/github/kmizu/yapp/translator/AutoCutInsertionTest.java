package com.github.kmizu.yapp.translator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.StringReader;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.tools.ToolProvider;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.github.kmizu.yapp.Ast;
import com.github.kmizu.yapp.parser.YappParser;
import com.github.kmizu.yapp.runtime.AbstractPackratParser;
import com.github.kmizu.yapp.runtime.Result;
import com.github.kmizu.yapp.tools.YappMain;

public class AutoCutInsertionTest {
  private static final String DISJOINT = """
      String start = left "!" %{"first"} / right "?" %{"second"} / "zz" %{"third"};
      left = "a" [0-4];
      right = "a" [5-9];
      """;

  private static final String VARIABLE_LENGTH = """
      String start = digits "a" "!" %{"first"} / digits "b" "?" %{"second"};
      digits = [0-9]+;
      """;

  @Rule public final TemporaryFolder temporary = new TemporaryFolder();

  @Test
  public void insertsAfterAReferenceThatDistinguishesTwoCharacterPrefixes() throws Exception {
    Ast.Grammar optimized = optimize(DISJOINT);
    Ast.N_Alternation choice = (Ast.N_Alternation) optimized.getRules().getFirst().body();
    Ast.N_Sequence first = (Ast.N_Sequence) choice.body().getFirst();
    assertTrue(first.body().get(0) instanceof Ast.NonTerminal);
    assertTrue(first.body().get(1) instanceof Ast.Cut);
    assertEquals(2, countCuts(optimized));
  }

  @Test
  public void leavesAlternativesAvailableWhenPrefixesOverlapOrAnalysisIsInconclusive() throws Exception {
    String[] grammars = {
      "S = \"a\" \"x\" / \"a\";",
      "S = \"a\" \"x\" / ();",
      "S = \"a\" \"x\" / [^b];",
      "S = \"a\" \"x\" / \"\\141\";",
      "S = \"a\" \"x\" / \"a\" <[ System.nanoTime(); ]> \"y\";",
      "S = \"a\" \"x\" / \"a\" <[ System.nanoTime(); ]> fail;",
      "S = \"a\" \"x\" / R; R <[ int counter = 0; ]> = \"b\";",
      "S = \"a\" \"x\" / \"a\" R; R = \"b\" R / ();"
    };
    for (String grammar : grammars) {
      assertEquals(grammar, 0, countCuts(optimize(grammar)));
      assertEquals(grammar, 0, countCuts(optimizeLLStar(grammar)));
    }
  }

  @Test
  public void generatedParsersAgreeOnSuccessConsumedLengthAndValue() throws Exception {
    assertGeneratedParsersAgree(DISJOINT, "--auto-cut-prefix", inputs("a05!?z", 3), "a0!", "first");
  }

  @Test
  public void llStarCommitsAfterTheDiscriminatorBeyondAnyNumberOfDigits() throws Exception {
    assertEquals(0, countCuts(optimize(VARIABLE_LENGTH)));
    Ast.Grammar optimized = optimizeLLStar(VARIABLE_LENGTH);
    assertEquals(1, countCuts(optimized));
    Ast.N_Alternation choice = (Ast.N_Alternation) optimized.getRules().getFirst().body();
    Ast.N_Sequence first = (Ast.N_Sequence) choice.body().getFirst();
    assertTrue(first.body().get(1) instanceof Ast.StringLiteral);
    assertTrue(first.body().get(2) instanceof Ast.Cut);

    List<String> examples = inputs("0ab!?", 4);
    for (int length : List.of(8, 9, 128, 4096)) {
      String digits = "1".repeat(length);
      for (String suffix : List.of("a!", "b?", "a?", "b!", "a", "b", "")) {
        examples.add(digits + suffix);
      }
    }
    assertGeneratedParsersAgree(VARIABLE_LENGTH, "--auto-cut-llstar", examples, "1".repeat(4096) + "a!", "first");
  }

  @Test
  public void llStarClosesConsumingTailRecursionAndLooksPastLongLiterals() throws Exception {
    String rightRecursive = VARIABLE_LENGTH.replace("digits = [0-9]+;", "digits = [0-9] digits / ();");
    String mutuallyRecursive = VARIABLE_LENGTH.replace("digits = [0-9]+;",
        "digits = [0-9] more / (); more = [0-9] digits / ();");
    assertEquals(1, countCuts(optimizeLLStar(rightRecursive)));
    assertEquals(1, countCuts(optimizeLLStar(mutuallyRecursive)));
    String longLiterals = "S = \"12345678a\" \"x\" / \"12345678b\";";
    assertEquals(0, countCuts(optimize(longLiterals)));
    assertEquals(1, countCuts(optimizeLLStar(longLiterals)));
    assertEquals(1, countCuts(optimizeLLStar("S = \"a\" \"x\" / !\"z\" \"b\";")));
    String digits = "1".repeat(384);
    assertGeneratedParsersAgree(mutuallyRecursive, "--auto-cut-llstar",
        List.of(digits + "a!", digits + "b?", digits + "b!", digits), digits + "b?", "second");
  }

  @Test
  public void llStarFallsBackForOpaquePathsAndAnalysisLimits() throws Exception {
    List<String> grammars = List.of(
        "S = \"a\" \"x\" / ()* \"b\";",
        "S = \"a\" \"x\" / R \"b\"; R = \"a\" R \"a\" / ();",
        "S = \"a\" \"x\" / R; R = R / \"b\";",
        "S = \"" + "a".repeat(5000) + "b\" \"x\" / \"" + "a".repeat(5000) + "c\";"
    );
    for (String grammar : grammars) {
      assertEquals(0, countCuts(optimizeLLStar(grammar)));
    }

    String effect = """
        String start <[ String marker = "clear"; ]> =
          digits "a" "!" %{"first"} /
          digits "a" <[ marker = "changed"; ]> "?" %{marker} /
          digits "a" %{marker};
        digits = [0-9]+;
        """;
    assertEquals(0, countCuts(optimizeLLStar(effect)));
    assertGeneratedParsersAgree(effect, "--auto-cut-llstar",
        List.of("1a!", "1a?", "1a", "1aX", "1"), "1a", "changed");
  }

  @Test
  public void failureProofCommitsBeforeAnArbitrarilyLongSharedRepetition() throws Exception {
    String grammar = """
        S = "a" [0-9]+ "!" / "a" [0-9]+ "!" "?";
        """;
    assertEquals(0, countCuts(optimizeLLStar(grammar)));
    Ast.Grammar optimized = optimizeFailure(grammar);
    Ast.N_Alternation choice = (Ast.N_Alternation) optimized.getRules().getFirst().body();
    Ast.N_Sequence first = (Ast.N_Sequence) choice.body().getFirst();
    assertTrue(first.body().get(1) instanceof Ast.Cut);
    assertEquals(1, countCuts(optimized));

    List<String> examples = inputs("a01!?", 4);
    String longInput = "a" + "1".repeat(4096);
    examples.add(longInput + "!");
    examples.add(longInput + "?");
    assertGeneratedParsersAgree(grammar, "--auto-cut-failure", examples, longInput + "!", null);
  }

  @Test
  public void failureProofRespectsPegPriorityGreedinessAndPredicates() throws Exception {
    List<String> grammars = List.of(
        """
        S = "a" ("x" / "xy") "!" / "axy?";
        """,
        """
        S = "a" [0-9]* "1" / "a1";
        """
    );
    for (String grammar : grammars) assertEquals(grammar, 0, countCuts(optimizeFailure(grammar)));
    assertEquals(1, countCuts(optimizeFailure("""
        S = "a" ("xy" / "x") "!" / "axy!" "?";
        """)));
    for (String grammar : List.of("""
        S = "a" ![0-9] "!" / "a1";
        """, """
        S = "a" &"x" "x" / "ay";
        """)) {
      Ast.N_Alternation choice = (Ast.N_Alternation) optimizeFailure(grammar).getRules().getFirst().body();
      Ast.N_Sequence first = (Ast.N_Sequence) choice.body().getFirst();
      assertTrue(grammar, first.body().get(1) instanceof Ast.NotPredicate);
      assertTrue(grammar, first.body().get(2) instanceof Ast.Cut);
    }
    assertGeneratedParsersAgree("""
        S = "a" ![0-9] "!" / "a1";
        """, "--auto-cut-failure", List.of("a!", "a1", "a2"), "a1", null);
    assertEquals(1, countCuts(optimizeFailure("""
        S = "a" ![0-9] "!" / "a!" "?";
        """)));
  }

  @Test
  public void failureProofKeepsEffectsOnFailedAlternativesAndUnknownRecursion() throws Exception {
    String grammar = """
        String S <[ String marker = "clear"; ]> =
          "a" [0-9]+ "!" /
          "a" <[ marker = "changed"; ]> "?" /
          "a" %{marker};
        """;
    assertEquals(0, countCuts(optimizeFailure(grammar)));
    assertGeneratedParsersAgree(grammar, "--auto-cut-failure", List.of("a", "a1!", "a?"), "a", "changed");
    assertEquals(1, countCuts(optimizeFailure("""
        S = "a" [0-9]+ "!" / "a" [0-9]+ "!" <[ System.nanoTime(); ]> fail;
        """)));
    assertEquals(0, countCuts(optimizeFailure("""
        S = "a" [0-9]+ "!" / "a" R;
        R = [0-9] R / ();
        """)));
  }

  private static Ast.Grammar optimizeFailure(String grammar) throws Exception {
    return new AutoCutInserterUsingFailure().translate(parse(grammar));
  }

  private void assertGeneratedParsersAgree(String source, String option, List<String> examples,
      String successfulInput, String successfulValue) throws Exception {
    Path directory = temporary.newFolder().toPath();
    Path grammar = directory.resolve("Sample.ypp");
    Files.writeString(grammar, source);
    assertTrue(new YappMain("--pre", "Baseline", grammar.toString(), directory.toString()).generate());
    assertTrue(new YappMain("--pre", "Optimized", option,
        grammar.toString(), directory.toString()).generate());

    var compiler = ToolProvider.getSystemJavaCompiler();
    assertNotNull("A JDK is required to compile generated parsers", compiler);
    Path runtimeClasses = Path.of(AbstractPackratParser.class.getProtectionDomain()
        .getCodeSource().getLocation().toURI());
    assertEquals(0, compiler.run(null, null, null, "-classpath", runtimeClasses.toString(),
        "-d", directory.toString(), directory.resolve("BaselineSample.java").toString(),
        directory.resolve("OptimizedSample.java").toString()));

    try (URLClassLoader loader = new URLClassLoader(new URL[] {directory.toUri().toURL()},
        getClass().getClassLoader())) {
      var baseline = loader.loadClass("BaselineSample").getConstructor(String.class);
      var optimized = loader.loadClass("OptimizedSample").getConstructor(String.class);
      for (String input : examples) {
        Result<?> expected = ((AbstractPackratParser<?>) baseline.newInstance(input)).parse();
        Result<?> actual = ((AbstractPackratParser<?>) optimized.newInstance(input)).parse();
        assertEquals(input, expected.isFailure(), actual.isFailure());
        if (!expected.isFailure()) {
          assertEquals(input, expected.getPos(), actual.getPos());
          assertEquals(input, expected.getValue(), actual.getValue());
        }
      }
      Result<?> example = ((AbstractPackratParser<?>) optimized.newInstance(successfulInput)).parse();
      assertFalse(example.isFailure());
      assertEquals(successfulValue, example.getValue());
    }
  }

  private static Ast.Grammar optimize(String grammar) throws Exception {
    return new AutoCutInserterUsingPrefixes().translate(parse(grammar));
  }

  private static Ast.Grammar optimizeLLStar(String grammar) throws Exception {
    return new AutoCutInserterUsingLLStar().translate(parse(grammar));
  }

  private static Ast.Grammar parse(String grammar) throws Exception {
    Ast.Grammar parsed = new YappParser(new StringReader(grammar)).parse();
    return new SyntaxSugarExpander().translate(parsed);
  }

  private static int countCuts(Ast.Grammar grammar) {
    int[] count = {0};
    grammar.accept(new Ast.DepthFirstVisitor<Void>() {
      @Override
      protected Void visit(Ast.Cut cut, Void context) {
        count[0]++;
        return null;
      }
    }, null);
    return count[0];
  }

  private static List<String> inputs(String alphabet, int maxLength) {
    List<String> inputs = new ArrayList<>(List.of(""));
    int start = 0;
    for (int length = 1; length <= maxLength; length++) {
      int end = inputs.size();
      for (int i = start; i < end; i++) {
        for (int j = 0; j < alphabet.length(); j++) {
          inputs.add(inputs.get(i) + alphabet.charAt(j));
        }
      }
      start = end;
    }
    return inputs;
  }
}
