package com.github.kmizu.yapp.translator;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.github.kmizu.yapp.Ast.Action;
import com.github.kmizu.yapp.Ast.CharClass;
import com.github.kmizu.yapp.Ast.Cut;
import com.github.kmizu.yapp.Ast.Empty;
import com.github.kmizu.yapp.Ast.Expression;
import com.github.kmizu.yapp.Ast.Fail;
import com.github.kmizu.yapp.Ast.Grammar;
import com.github.kmizu.yapp.Ast.N_Alternation;
import com.github.kmizu.yapp.Ast.N_Sequence;
import com.github.kmizu.yapp.Ast.NonTerminal;
import com.github.kmizu.yapp.Ast.Repetition;
import com.github.kmizu.yapp.Ast.Rule;
import com.github.kmizu.yapp.Ast.SetValueAction;
import com.github.kmizu.yapp.Ast.StringLiteral;
import com.github.kmizu.yapp.Ast.Wildcard;
import com.github.kmizu.yapp.Symbol;

/** Commits to an ordered alternative once its consumed prefix excludes the remaining alternatives. */
public final class AutoCutInserterUsingPrefixes extends AbstractGrammarExpander<AutoCutInserterUsingPrefixes.Analysis> {
  private static final int MAX_PREFIX_LENGTH = 8;
  private static final int MAX_PATHS = 64;
  private static final int MAX_RULE_DEPTH = 32;

  // An open path ends at an opaque expression or an analysis limit. Its suffix is unconstrained.
  private record Prefix(List<BitSet> characters, boolean open) {
    boolean overlaps(Prefix other) {
      int commonLength = Math.min(characters.size(), other.characters.size());
      for (int i = 0; i < commonLength; i++) {
        if (!characters.get(i).intersects(other.characters.get(i))) return false;
      }
      // Different lengths can still match the same input, since PEG matches are prefixes.
      return true;
    }
  }

  private static final List<Prefix> EPSILON = List.of(new Prefix(List.of(), false));
  private static final List<Prefix> UNKNOWN = List.of(new Prefix(List.of(), true));

  @Override
  public Grammar expand(Grammar grammar) {
    return expand(grammar, new Analysis(grammar));
  }

  @Override
  protected Expression visit(N_Alternation choice, Analysis analysis) {
    List<Expression> alternatives = new ArrayList<>(choice.body());
    List<Prefix> remaining = List.of();
    for (int i = alternatives.size() - 1; i >= 0; i--) {
      Expression original = choice.body().get(i);
      Expression rewritten = accept(original, analysis);
      if (i < alternatives.size() - 1 && original instanceof N_Sequence sequence) {
        int index = cutIndex(sequence, remaining, analysis);
        if (index >= 0) {
          List<Expression> parts = new ArrayList<>(((N_Sequence) rewritten).body());
          parts.add(index, new Cut(parts.get(index).pos()));
          rewritten = new N_Sequence(sequence.pos(), parts);
        }
      }
      alternatives.set(i, rewritten);
      remaining = union(analysis.prefixes(original), remaining);
    }
    return new N_Alternation(choice.pos(), alternatives);
  }

  private static int cutIndex(N_Sequence sequence, List<Prefix> remaining, Analysis analysis) {
    List<Expression> parts = sequence.body();
    if (parts.stream().anyMatch(Cut.class::isInstance)) return -1;

    List<Prefix> consumed = EPSILON;
    for (int i = 0; i < parts.size() - 1; i++) {
      consumed = concatenate(consumed, analysis.prefixes(parts.get(i)));
      if (consumed.isEmpty()) return -1;

      if (consumed.stream().allMatch(prefix -> !prefix.characters().isEmpty()
          && remaining.stream().noneMatch(prefix::overlaps))) {
        return i + 1;
      }
      if (consumed.stream().allMatch(Prefix::open)) return -1;
    }
    return -1;
  }

  private static List<Prefix> union(List<Prefix> left, List<Prefix> right) {
    if (left == UNKNOWN || right == UNKNOWN) return UNKNOWN;
    if (left.isEmpty()) return right;
    if (right.isEmpty()) return left;
    if (left.size() + right.size() > MAX_PATHS) return UNKNOWN;
    List<Prefix> result = new ArrayList<>(left);
    result.addAll(right);
    return result;
  }

  private static List<Prefix> concatenate(List<Prefix> left, List<Prefix> right) {
    List<Prefix> result = new ArrayList<>();
    for (Prefix prefix : left) {
      if (prefix.open()) {
        result.add(prefix);
      } else {
        for (Prefix suffix : right) {
          List<BitSet> characters = new ArrayList<>(prefix.characters());
          int suffixLength = Math.min(MAX_PREFIX_LENGTH - characters.size(), suffix.characters().size());
          characters.addAll(suffix.characters().subList(0, suffixLength));
          result.add(new Prefix(characters, suffix.open() || suffixLength < suffix.characters().size()));
          if (result.size() > MAX_PATHS) return UNKNOWN;
        }
      }
      if (result.size() > MAX_PATHS) return UNKNOWN;
    }
    return result;
  }

  static final class Analysis {
    private final Map<Symbol, Rule> rules = new HashMap<>();
    private final Map<Symbol, List<Prefix>> summaries = new HashMap<>();
    private final Set<Symbol> active = new HashSet<>();

    Analysis(Grammar grammar) {
      for (Rule rule : grammar) rules.put(rule.name(), rule);
    }

    List<Prefix> prefixes(Expression expression) {
      return switch (expression) {
        case StringLiteral literal -> literal.var() == null ? literal(literal.value()) : UNKNOWN;
        case CharClass characterClass -> characterClass.var() == null ? characters(characterClass) : UNKNOWN;
        case Wildcard wildcard -> wildcard.var() == null ? wildcard() : UNKNOWN;
        case Empty ignored -> EPSILON;
        case Fail ignored -> List.of();
        case NonTerminal ref -> ref.var() == null ? rule(ref.name()) : UNKNOWN;
        case N_Sequence sequence -> sequence(sequence);
        case N_Alternation choice -> choice(choice);
        case Repetition repetition -> union(EPSILON, prefixes(repetition.body()).stream()
            .map(prefix -> new Prefix(prefix.characters(), true)).toList());
        // These actions run after the body. Keep the prefix required to reach the action,
        // even if the enclosing alternative always fails later.
        case Action action -> concatenate(prefixes(action.body()), UNKNOWN);
        case SetValueAction action -> concatenate(prefixes(action.body()), UNKNOWN);
        // Cuts, predicates and unsupported expressions may truncate the proof or run user code.
        default -> UNKNOWN;
      };
    }

    private List<Prefix> sequence(N_Sequence sequence) {
      List<Prefix> result = EPSILON;
      for (Expression part : sequence) {
        result = concatenate(result, prefixes(part));
        if (result.stream().allMatch(Prefix::open)) break;
      }
      return result;
    }

    private List<Prefix> choice(N_Alternation choice) {
      List<Prefix> result = List.of();
      for (Expression alternative : choice) {
        result = union(result, prefixes(alternative));
        if (result == UNKNOWN) break;
      }
      return result;
    }

    private List<Prefix> rule(Symbol name) {
      List<Prefix> cached = summaries.get(name);
      if (cached != null) return cached;

      Rule rule = rules.get(name);
      if (rule == null || rule.code() != null || active.size() >= MAX_RULE_DEPTH || !active.add(name)) {
        return UNKNOWN;
      }
      List<Prefix> result = prefixes(rule.body());
      active.remove(name);
      summaries.put(name, result);
      return result;
    }

    private static List<Prefix> literal(String rawText) {
      // StringLiteral values retain their Java escapes until the generated source is compiled.
      String text;
      try {
        text = rawText.translateEscapes();
      } catch (IllegalArgumentException invalidEscape) {
        return UNKNOWN;
      }
      List<BitSet> characters = new ArrayList<>();
      for (int i = 0; i < Math.min(text.length(), MAX_PREFIX_LENGTH); i++) {
        characters.add(InputCharacterSets.of(text.charAt(i)));
      }
      return List.of(new Prefix(characters, text.length() > MAX_PREFIX_LENGTH));
    }

    private static List<Prefix> characters(CharClass characterClass) {
      BitSet set = InputCharacterSets.of(characterClass);
      return set.isEmpty() ? List.of() : List.of(new Prefix(List.of(set), false));
    }

    private static List<Prefix> wildcard() {
      return List.of(new Prefix(List.of(InputCharacterSets.ANY), false));
    }
  }
}
